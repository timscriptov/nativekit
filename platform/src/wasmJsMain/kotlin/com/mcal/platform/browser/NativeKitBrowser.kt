@file:OptIn(com.mcal.capture.browser.BrowserCaptureHostApi::class, com.mcal.webview.WebViewHostApi::class)
package com.mcal.platform.browser

import com.mcal.input.InputDispatcher
import com.mcal.input.browser.BrowserInput
import com.mcal.capture.browser.BrowserCaptureFactory
import com.mcal.lifecycle.*
import com.mcal.platform.*
import com.mcal.rhi.*
import com.mcal.text.*
import com.mcal.ui.geometry.UiInsets
import com.mcal.ui.input.PrimaryModifier
import com.mcal.ui.input.UiInputController
import com.mcal.ui.render.TextEngineUiTextMeasurer
import com.mcal.ui.renderer.GraphicsCanvas
import com.mcal.ui.runtime.UiScene
import com.mcal.ui.semantics.BrowserUiAccessibilityBridge
import kotlinx.browser.document
import kotlinx.coroutines.*
import org.w3c.dom.HTMLElement
import com.mcal.webview.WebViewHostKind
import kotlin.math.sqrt

public data class BrowserWindowOptions(
    public val mountId: String? = null,
    public val backend: WgpuBackend = WgpuBackend.Auto,
    public val software: Boolean = false,
    public val onError: (Throwable) -> Unit = { reportBrowser(it.stackTraceToString()) },
)

/** An owned browser application. Close requests teardown; awaitClosed joins its app jobs and fonts. */
public class BrowserApplication internal constructor(private val owner: BrowserWindowHost) : AutoCloseable {
    public val window: ApplicationWindow get() = owner.applicationWindow()
    public val capabilities: WgpuCapabilities get() = owner.capabilities()
    public suspend fun readSnapshot(): WgpuSnapshot = owner.readSnapshot()
    public suspend fun awaitClosed(): Unit = owner.awaitClosed()
    override fun close(): Unit = owner.requestClose()
}

/** Browser entrypoints used by SDK launchers. Screens still implement NativeKitApplication in commonMain. */
public object NativeKitBrowser {
    /** Full-page launcher used by the Gradle plugin, including loading and recoverable error UI. */
    public fun launchPage(application: () -> NativeKitApplication): Job =
        CoroutineScope(Dispatchers.Main).launch {
            var running: BrowserApplication? = null
            try {
                running = open(application(), BrowserWindowOptions(onError = {
                    reportBrowser(it.stackTraceToString()); browserStartupFailed()
                }))
                browserStartupReady()
                running.awaitClosed()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                // Once open, the host has already reported runtime failures through onError.
                if (running == null) { reportBrowser(error.stackTraceToString()); browserStartupFailed() }
            } finally {
                running?.close()
                withContext(NonCancellable) { try { running?.awaitClosed() } catch (_: Throwable) {} }
            }
        }

    public suspend fun open(application: NativeKitApplication, options: BrowserWindowOptions = BrowserWindowOptions()): BrowserApplication {
        val owner = BrowserWindowHost(application, options)
        try { owner.start(); currentCoroutineContext().ensureActive(); return BrowserApplication(owner) }
        catch (error: Throwable) {
            owner.requestClose()
            withContext(NonCancellable) {
                try { owner.awaitClosed() } catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
            }
            throw error
        }
    }

    public fun launch(application: NativeKitApplication, options: BrowserWindowOptions = BrowserWindowOptions()): Job =
        CoroutineScope(Dispatchers.Main).launch {
            var running: BrowserApplication? = null
            try { running = open(application, options); running.awaitClosed() }
            catch (error: CancellationException) { throw error }
            catch (error: Throwable) { if (running == null) options.onError(error) }
            finally {
                running?.close()
                withContext(NonCancellable) { try { running?.awaitClosed() } catch (_: Throwable) {} }
            }
        }
}

internal class BrowserWindowHost(private val application: NativeKitApplication, private val options: BrowserWindowOptions) {
    private val identity=application.requireIdentity()
    private var imageResources:WindowImageResources?=null
    private var startup:Deferred<Unit>?=null
    private val lifecycle = Lifecycle()
    private val input = InputDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, error -> report(error) })
    private val closed = CompletableDeferred<Unit>()
    private val sizeReady = CompletableDeferred<Unit>()
    private val dom = browserDom(options.mountId, ::frame, ::stateChanged)
    private val webViewHost = PlatformWebViewHost(WebViewHostKind.BrowserElement, 0, elementId = dom.rootId,
        dispatcher = Dispatchers.Main.immediate, checkThread = {})
    private val services = BrowserServices(dom.rootId)
    private var fonts: TextEngine? = null
    private var scene: UiScene? = null
    private var accessibility: BrowserUiAccessibilityBridge? = null
    private var window: ApplicationWindow? = null
    private var textInput: BrowserTextInput? = null
    private var capture: BrowserCaptureFactory? = null
    private var controller: UiInputController? = null
    private var bindings: BrowserInput? = null
    private var gpu: WgpuContext? = null
    private var device: WgpuGraphicsDevice? = null
    private var ready = false
    private var created = false
    private var closing = false
    private var released = false
    private var recovering = false
    private var recoveries = 0
    private var recovery: Deferred<Unit>? = null
    private var effectiveBackend = options.backend
    private var failure: Throwable? = null
    private var failureReported = false
    private var forceDraw = true
    private var lastTime = 0.0
    private var viewport = Triple(0, 0, 0f)
    private var focused: Boolean? = null

    suspend fun start() {
        val starting = scope.async(start = CoroutineStart.UNDISPATCHED) { initialize() };startup=starting
        try { starting.await() } catch (error: Throwable) { starting.cancel(); throw error }
    }
    private suspend fun initialize() {
        stateChanged()
        val runtime = TextRuntime.open()
        try {
            val bytes = coroutineScope {
                listOf("Inter.ttf", "JetBrainsMono-Regular.ttf", "NotoSerif.ttf", "NotoSansArabic.ttf", "NotoSansHebrew.ttf")
                    .map { async { browserResource("fonts/$it") } }.awaitAll()
            }
            currentCoroutineContext().ensureActive()
            fonts = runtime.create(bytes)
        } finally { runtime.close() }
        checkOpen()
        val text = checkNotNull(fonts)
        val editing = BrowserTextInput(dom.rootId) { forceDraw = true; requestFrame() }
        textInput = editing
        val ui = UiScene(TextEngineUiTextMeasurer(text) { viewport.third.takeIf { it > 0f } ?: 1f }, editing)
        scene = ui
        accessibility = BrowserUiAccessibilityBridge(checkNotNull(document.getElementById(dom.rootId)) as HTMLElement)
        val devices = BrowserCaptureFactory(dom.rootId, scope) { layout ->
            if (layout) { window?.clearImageCache(); ui.invalidate() }
            forceDraw = true; requestFrame()
        }
        capture = devices
        val images=WindowImageResources(scope,lifecycle,identity);imageResources=images
        images.open()
        currentCoroutineContext().ensureActive();checkOpen()
        val appWindow = ApplicationWindow(ui, input, scope, lifecycle, devices, system = services, webViewHost = webViewHost, imageResources = imageResources, requestClose = ::requestClose)
        window = appWindow
        controller = UiInputController(ui, input, onBack = {
            if (!ui.dismissModal()) appWindow.onBack()
        }, primary = if (browserUsesMeta()) PrimaryModifier.Meta else PrimaryModifier.Control)
        bindings = BrowserInput.bind(dom.rootId, input, ::fail)
        sizeReady.await(); checkOpen()
        openGraphics()
        currentCoroutineContext().ensureActive(); checkOpen()
        lifecycle.moveTo(LifecycleState.Created)
        created = true
        application.create(appWindow)
        checkOpen(); ready = true
        dom.focusCanvas(); stateChanged(); draw(1f / 60)
        requestFrame()
    }

    private fun checkOpen() { if (closing) throw CancellationException("Browser application is closing") }
    fun applicationWindow(): ApplicationWindow = checkNotNull(window) { "Application is not initialized" }
    fun capabilities(): WgpuCapabilities = checkNotNull(gpu) { "Renderer is not available" }.capabilities
    suspend fun readSnapshot(): WgpuSnapshot {
        var lastFailure: WgpuException? = null
        repeat(4) {
            checkOpen(); check(ready) { "Renderer is not ready" }
            if (recovering) recovery?.await()
            checkOpen()
            val current = checkNotNull(gpu) { "Renderer is not available" }
            try {
                draw(0f)
                val pixels = current.readSnapshot()
                if (!recovering && current === gpu) return pixels
            } catch (error: WgpuException) {
                if (closing) throw error
                val replaced = recovering || current !== gpu
                if (error.status != -4 && !(error.status == -2 && replaced)) throw error
                lastFailure = error
                if (!replaced) recover(error)
            }
            recovery?.await()
        }
        throw lastFailure ?: WgpuException(-4, "Renderer could not produce a stable snapshot")
    }
    suspend fun awaitClosed() { closed.await() }

    private fun report(error: Throwable) {
        try { options.onError(error) } catch (secondary: Throwable) {
            reportBrowser(error.stackTraceToString()); reportBrowser(secondary.stackTraceToString())
        }
    }
    private fun fail(error: Throwable) {
        if (closing) return
        failure = error; failureReported = true; report(error); requestClose()
    }
    fun requestClose() {
        if (closing) return
        closing = true
        sizeReady.cancel(CancellationException("Browser application is closing"))
        // Never dispose a GPU/scene reentrantly from a composition or input callback.
        deferBrowser(::release)
    }
    private fun release() {
        if (released) return
        released = true; ready = false
        fun dispose(action: () -> Unit) { try { action() } catch (error: Throwable) {
            if (failure == null) failure = error else if (failure !== error) failure?.addSuppressed(error)
        } }
        dispose { window?.saveStateBeforeClose() }
        dispose { startup?.cancel() }
        dispose { scene?.close() }
        dispose { imageResources?.stop() }
        dispose { lifecycle.moveTo(LifecycleState.Destroyed) }
        dispose { webViewHost.dispose() }
        dispose { services.close() }
        dispose { capture?.dispose() }; capture = null
        dispose { scope.cancel() }
        dispose { bindings?.close() }; bindings = null
        dispose { scene?.focus(null) }
        dispose { controller?.close() }; controller = null
        dispose { accessibility?.close() }; accessibility = null
        dispose { textInput?.dispose() }; textInput = null
        dispose { window?.clearImageCache() }
        dispose { releaseGraphics() }
        dispose { input.close() }
        CoroutineScope(Dispatchers.Main).launch {
            scope.coroutineContext[Job]?.join()
            try { scene?.closeAndJoin() } catch (error: Throwable) { dispose { throw error } }
            val images=imageResources;imageResources=null
            try { images?.closeAndJoin() } catch (error:Throwable) { dispose { throw error } }
            try { window?.webViews?.closeAndJoin() } catch (error: Throwable) { dispose { throw error } }
            dispose { dom.close() }
            dispose { if (created) application.closed() }
            scene = null
            dispose { fonts?.close() }; fonts = null
            failure?.let {
                if (!failureReported) { failureReported = true; report(it) }
                closed.completeExceptionally(it)
            } ?: closed.complete(Unit)
        }
    }
    private fun releaseGraphics(recoveringDevice: Boolean = false) {
        val previous = device; device = null
        val kernel = gpu; gpu = null
        var failure: Throwable? = null
        try { previous?.close() }
        catch (error: Throwable) {
            if (error !is WgpuException || error.status != -4 && error.status != -2) failure = error
        }
        try { kernel?.close() }
        catch (error: Throwable) {
            val first = failure
            if (first == null) failure = error else if (first !== error) first.addSuppressed(error)
        }
        viewport = Triple(0, 0, 0f)
        if (!recoveringDevice) failure?.let { throw it }
    }
    private suspend fun openGraphics() {
        // Probe limits before allocating the full viewport, including very large/DPI-scaled mounts.
        val context = try { WgpuContext.openForCanvas(dom.canvasId, 1, 1, 1f, effectiveBackend, options.software) }
        catch (error: WgpuException) {
            if (error.status != -4 || options.backend != WgpuBackend.Auto || effectiveBackend == WgpuBackend.Canvas2D) throw error
            // Context selection is irreversible in browsers. Keep the SDK root/input owner,
            // replace its canvas, then select the compatibility driver on the fresh surface.
            dom.replaceCanvas(); effectiveBackend = WgpuBackend.Canvas2D
            WgpuContext.openForCanvas(dom.canvasId, 1, 1, 1f, effectiveBackend)
        }
        try {
            currentCoroutineContext().ensureActive(); checkOpen()
            val (width, height, scale) = viewport(context)
            val graphics = WgpuGraphicsDevice(context, checkNotNull(fonts))
            gpu = context; device = graphics
            graphics.resize(width, height, scale)
            viewport = Triple(width, height, scale); forceDraw = true
        } catch (error: Throwable) { context.close(); throw error }
    }
    private fun requestFrame() { if (!closing && dom.visible) dom.requestFrame() }
    private fun stateChanged() {
        if (closing) return
        try {
            if (!dom.connected) { requestClose(); return }
            if (dom.width > 0 && dom.height > 0) sizeReady.complete(Unit)
            if (!ready) return
            val active = dom.visible && dom.focused
            capture?.setActive(dom.visible)
            if (focused != active) { focused = active; bindings?.focus(active) }
            lifecycle.moveTo(if (!dom.visible) LifecycleState.Created else if (active) LifecycleState.Resumed else LifecycleState.Started)
            if (!dom.visible) { device?.resize(0, 0); viewport = Triple(0, 0, 0f); lastTime = 0.0 }
            forceDraw = true; requestFrame()
        } catch (error: Throwable) { fail(error) }
    }
    private fun frame(time: Double) {
        if (closing || !ready || !dom.visible) return
        try {
            webViewHost.pump()
            bindings?.pollGamepads()
            if (!recovering && dom.surfaceLost) throw WgpuException(-4, "Browser surface was lost")
            val seconds = if (lastTime == 0.0) 1f / 60 else ((time - lastTime) / 1000).toFloat().coerceIn(0f, .05f)
            lastTime = time
            if (!recovering) draw(seconds)
        } catch (error: WgpuException) {
            if (error.status == -4) recover(error) else fail(error)
        } catch (error: Throwable) { fail(error) }
        requestFrame()
    }
    private fun recover(error: Throwable) {
        if (recovering || closing) return
        if (++recoveries > 3) { fail(error); return }
        if (options.backend == WgpuBackend.Auto && gpu?.capabilities?.backend == WgpuBackend.WebGPU)
            effectiveBackend = WgpuBackend.WebGL2
        recovering = true; bindings?.focus(false); focused = null
        val next = scope.async(start = CoroutineStart.LAZY) {
            try {
                releaseGraphics(recoveringDevice = true); dom.replaceCanvas(); openGraphics()
                scene?.invalidateFontMetrics(); recovering = false; lastTime = 0.0; stateChanged()
            } catch (failure: CancellationException) { throw failure }
            catch (failure: Throwable) { recovering = false; fail(failure); throw failure }
        }
        recovery = next
        next.start()
    }
    private fun viewport(context: WgpuContext): Triple<Int, Int, Float> {
        val width = maxOf(1.0, dom.width); val height = maxOf(1.0, dom.height)
        // Bound both each dimension and total pixels before allocating the drawable/readback.
        val scale = minOf(dom.scale, context.capabilities.maxTextureSize / maxOf(width, height),
            sqrt(16_777_216.0 / width / height))
        return Triple((width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1), scale.toFloat())
    }
    private fun draw(seconds: Float) {
        val graphics = device ?: return
        val ui = scene ?: return
        if (!dom.visible || recovering) return
        val (width, height, scale) = viewport(checkNotNull(gpu))
        if (viewport != Triple(width, height, scale)) {
            graphics.resize(width, height, scale); viewport = Triple(width, height, scale); forceDraw = true
        }
        val composition = ui.compositionCount; val layout = ui.layoutCount
        val animated = ui.needsAnimationFrame || controller?.needsFrame == true || ui.isPointerActive
        val changed = controller?.update(seconds) == true
        ui.withHostFrame {
            ui.prepare(width / scale, height / scale, UiInsets(dom.insetLeft.toFloat(), dom.insetTop.toFloat(),
                dom.insetRight.toFloat(), dom.insetBottom.toFloat()))
            accessibility?.update(ui.semantics()) { request ->
                ui.performAccessibilityAction(request).also { handled -> if (handled) { forceDraw = true; requestFrame() } }
            }
            if (forceDraw || animated || changed || composition != ui.compositionCount || layout != ui.layoutCount) {
                ui.draw(GraphicsCanvas(graphics.beginFrame(ui.theme.colors.surface), { window?.resolveImage(it) }, ui.theme.colors.surfaceContainer), seconds)
                graphics.present(); forceDraw = graphics.lastFrame != WgpuFrame.Presented
            }
        }
    }
}
