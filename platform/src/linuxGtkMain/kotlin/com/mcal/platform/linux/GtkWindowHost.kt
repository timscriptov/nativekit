@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class, com.mcal.webview.WebViewHostApi::class, com.mcal.audio.AudioHostApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class, com.mcal.image.ImageHostApi::class)
package com.mcal.platform.linux

import com.mcal.image.NativeImageRuntime
import com.mcal.input.InputDispatcher
import com.mcal.lifecycle.*
import com.mcal.platform.*
import com.mcal.platform.desktop.*
import com.mcal.platform.gtk.*
import com.mcal.rhi.*
import com.mcal.text.*
import com.mcal.ui.geometry.UiInsets
import com.mcal.ui.geometry.UiRect
import com.mcal.ui.input.UiInputController
import com.mcal.ui.render.TextEngineUiTextMeasurer
import com.mcal.ui.renderer.GraphicsCanvas
import com.mcal.ui.runtime.UiScene
import com.mcal.ui.semantics.NativeUiAccessibilityBridge
import com.mcal.webview.WebViewHostKind
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import platform.posix.*
import kotlin.concurrent.atomics.AtomicInt
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal actual fun runGtkHost(application: NativeKitApplication, options: LinuxWindowOptions, required: Boolean): Boolean {
    val identity=application.requireIdentity()
    val native = GtkNative.prepare(options, requireWebKit = true)
    if (native == null) {
        if (required) throw SystemServiceUnavailableException("GTK host or its native WebKit surfaces are unavailable")
        return false
    }
    GtkWindowHost(application, options, native,identity).run()
    return true
}

/** GTK owns both sibling surfaces; renderer lease and WebKit children are released before the parent. */
private class GtkWindowHost(private val application: NativeKitApplication, private val options: LinuxWindowOptions,
    private val native: GtkNative,private val identity:ApplicationIdentity) {
    private var imageResources:WindowImageResources?=null
    private val input = InputDispatcher()
    private val lifecycle = Lifecycle()
    private val closeRequested = AtomicInt(0)
    private val parentRequests = mutableMapOf<ULong, CancellableContinuation<String>>()
    private var nextParent = 0uL
    private var dispatcher: DesktopUiDispatcher? = null
    private var scope: CoroutineScope? = null
    private var scene: UiScene? = null
    private var window: ApplicationWindow? = null
    private var capture: DesktopCaptureHost? = null
    private var controller: UiInputController? = null
    private var textInput: GtkTextInput? = null
    private var bindings: GtkInput? = null
    private var services: GtkServices? = null
    private var webHost: PlatformWebViewHost? = null
    private var accessibility: NativeUiAccessibilityBridge? = null
    private var text: TextEngine? = null
    private var gpu: NativeWgpuContext? = null
    private var graphics: WgpuGraphicsDevice? = null
    private var nativeSize = GtkSize(0, 0, 0, 0, 1f, 0, 0, false, false, false)
    private var drawable = Triple(0, 0, 0f)
    private var runtime = ""
    private var effectiveBackend = options.backend
    private var recoveries = 0
    private var failure: Throwable? = null
    private var created = false
    private var closing = false
    private var forceDraw = true

    fun run() {
        try { initialize(); loop() }
        catch (error: Throwable) { fail(error) }
        finally { release() }
        failure?.let { throw it }
    }
    private fun fail(error: Throwable) {
        val first = failure
        if (first == null) failure = error else if (first !== error) first.addSuppressed(error)
        closing = true
    }
    private fun initialize() {
        require(options.width in 1..8192 && options.height in 1..8192)
        val queue = DesktopUiDispatcher(native::wake, ::fail); dispatcher = queue
        val ownerScope = CoroutineScope(SupervisorJob() + queue + CoroutineExceptionHandler { _, error -> fail(error) })
        scope = ownerScope
        val root = desktopExecutableDirectory()
        runtime = options.runtimePath ?: desktopRuntimePath(root)
        val resources = options.resourcesDirectory ?: "$root/resources"
        val fonts = listOf("Inter.ttf", "JetBrainsMono-Regular.ttf", "NotoSerif.ttf", "NotoSansArabic.ttf", "NotoSansHebrew.ttf")
            .map { desktopReadResource("$resources/fonts/$it") }
        val engine = NativeTextEngine.open(fonts, libraryPath = runtime); text = engine
        val editing = GtkTextInput(native); textInput = editing
        val ui = UiScene(TextEngineUiTextMeasurer(engine) { drawable.third.takeIf { it > 0f } ?: 1f }, editing); scene = ui
        val system = GtkServices(ownerScope, ::portalParent); services = system
        val thread = desktopThreadId()
        val web = PlatformWebViewHost(WebViewHostKind.LinuxGtkContainer, native.overlay.toLong(), dispatcher = queue,
            helperLibraryPath = runtime.replace('\\', '/').substringBeforeLast('/', "."),
            scale = { nativeSize.scale }, checkThread = { check(desktopThreadId() == thread) { "Web views belong to the GTK thread" } })
        webHost = web
        lateinit var owner: ApplicationWindow
        val probe = ownerScope.async {
            val images=WindowImageResources(ownerScope,lifecycle,identity,imageContext=NativeImageRuntime.context(runtime));imageResources=images
            images.open();ensureActive()
            openDesktopCaptureHost(ownerScope, runtime, { layout ->
                if (layout) ui.invalidateLayout() else ui.invalidateDraw()
                forceDraw = true
            }) { owner.audio.acquireInputSession() }
        }
        while (!probe.isCompleted) {
            queue.drain(); native.pump()
            var count = 0
            while (count++ < 256) {
                val event = native.poll() ?: break
                if (event.type == 1) { closing = true; probe.cancel() }
                if (event.type == 13) { fail(IllegalStateException("GTK renderer surface was lost")); probe.cancel() }
            }
            if (closing) probe.cancel()
            desktopSleep(1u)
        }
        if (closing && probe.isCancelled) return
        val selected = probe.getCompleted(); capture = selected
        if (closing) return
        owner = ApplicationWindow(ui, input, ownerScope, lifecycle, captureFactory = selected, system = system, webViewHost = web, imageResources = imageResources, requestClose = {
            if (closeRequested.compareAndSet(0, 1)) queue.dispatch(EmptyCoroutineContext, Runnable { closing = true })
        })
        window = owner
        controller = UiInputController(ui, input, onBack = { if (!ui.dismissModal() && !owner.onBack()) owner.close() })
        bindings = GtkInput(input, editing, close = { closing = true }, changed = { forceDraw = true }, drop = system::drop)
        val generation = DesktopRunner.windowGeneration()
        accessibility = NativeUiAccessibilityBridge.open(0uL, generation, generation, options.title, runtime)
        openGraphics()
        native.checkStatus(nk_gtk_host_set_visible(native.pointer, 1))
        native.checkStatus(nk_gtk_host_focus_renderer(native.pointer))
        lifecycle.moveTo(LifecycleState.Created)
        created = true; application.create(owner)
        syncSize(); forceDraw = true
    }
    private fun surface(): WgpuSurface = when (native.surface.kind) {
        1 -> {
            val lib = checkNotNull(dlopen("libX11.so.6", RTLD_NOW or RTLD_LOCAL))
            try {
                val screen = checkNotNull(dlsym(lib, "XDefaultScreen")).reinterpret<CFunction<(COpaquePointer) -> Int>>()
                val display = checkNotNull(native.surface.display.toLong().toCPointer<ByteVar>())
                WgpuSurface(WgpuSurface.Kind.Xlib, native.surface.display, native.surface.window, screen(display))
            } finally { dlclose(lib) }
        }
        2 -> WgpuSurface(WgpuSurface.Kind.Wayland, native.surface.display, native.surface.window)
        else -> error("Unknown GTK renderer surface")
    }
    private fun openGraphics() {
        val kernel = NativeWgpuContext.open(1, 1, surface = surface(), backend = effectiveBackend,
            software = options.software, libraryPath = runtime)
        gpu = kernel
        try { graphics = WgpuGraphicsDevice(kernel, checkNotNull(text)) }
        catch (error: Throwable) { gpu = null; kernel.close(); throw error }
    }
    private fun closeGraphics() {
        val device = graphics; graphics = null
        val kernel = gpu; gpu = null
        var error: Throwable? = null
        try { device?.close() } catch (failure: Throwable) { error = failure }
        try { kernel?.close() } catch (failure: Throwable) { if (error == null) error = failure else error.addSuppressed(failure) }
        drawable = Triple(0, 0, 0f)
        error?.let { throw it }
    }
    private suspend fun portalParent(): String = withTimeout(5000) { suspendCancellableCoroutine { continuation ->
        check(nextParent < ULong.MAX_VALUE); val token = ++nextParent
        parentRequests[token] = continuation
        continuation.invokeOnCancellation {
            val work = Runnable { parentRequests.remove(token) }
            val queue = dispatcher
            if (queue != null && queue.isDispatchNeeded(EmptyCoroutineContext)) queue.dispatch(EmptyCoroutineContext, work) else work.run()
        }
        if (!continuation.isActive) return@suspendCancellableCoroutine
        try { native.checkStatus(nk_gtk_host_parent_request(native.pointer, token)) }
        catch (error: Throwable) { parentRequests.remove(token)?.resumeWithException(error) }
    } }
    private fun parentResult(event: GtkEvent) {
        val request = parentRequests.remove(event.token) ?: return
        if (!request.isActive) return
        if (event.error == 0 && !event.text.isNullOrBlank()) request.resume(event.text)
        else request.resumeWithException(SystemServiceUnavailableException("GTK could not export a portal parent"))
    }
    private fun syncSize() {
        val value = native.size(); nativeSize = value
        bindings?.windowFocus(value.focused)
        capture?.setActive(value.visible)
        lifecycle.moveTo(if (!value.visible) LifecycleState.Created else if (value.focused) LifecycleState.Resumed else LifecycleState.Started)
        if (!value.visible && drawable.first > 0) { graphics?.resize(0, 0); drawable = Triple(0, 0, 0f) }
    }
    private fun loop() {
        var previous = desktopMonotonicMillis()
        while (!closing) {
            dispatcher?.drain(); native.pump(); webHost?.pump()
            if ((accessibility?.pollActions() ?: 0) > 0) forceDraw = true
            var count = 0
            while (!closing && count++ < 256) {
                val event = native.poll() ?: break
                if (event.type == 17) parentResult(event) else bindings?.event(event)
            }
            dispatcher?.drain(); if (closing) break
            syncSize()
            val now = desktopMonotonicMillis(); val seconds = ((now - previous) / 1000f).coerceIn(0f, .05f); previous = now
            if (lifecycle.state.value.isAtLeast(LifecycleState.Started)) {
                try { draw(seconds) }
                catch (error: WgpuException) {
                    if (error.status != -4 || ++recoveries > 3) throw error
                    if (options.backend == WgpuBackend.Auto)
                        effectiveBackend = desktopRecoveryBackend(checkNotNull(gpu).capabilities.backend)
                    closeGraphics(); openGraphics(); scene?.invalidateFontMetrics(); forceDraw = true
                }
            }
            desktopSleep(if (checkNotNull(scene).needsAnimationFrame || forceDraw) 8u else 16u)
        }
    }
    private fun draw(seconds: Float) {
        val ui = checkNotNull(scene); val device = checkNotNull(graphics); val kernel = checkNotNull(gpu)
        val value = nativeSize
        if (value.drawableWidth <= 0 || value.drawableHeight <= 0 || value.width <= 0) return
        val next = desktopViewport(value.width, value.drawableWidth, value.drawableHeight, kernel.capabilities.maxTextureSize)
        if (drawable != next) { device.resize(next.first, next.second, next.third); drawable = next; forceDraw = true }
        val composition = ui.compositionCount; val layout = ui.layoutCount
        val animated = ui.needsAnimationFrame || ui.isPointerActive || controller?.needsFrame == true
        val changed = controller?.update(seconds) == true
        ui.withHostFrame {
            ui.prepare(drawable.first / drawable.third, drawable.second / drawable.third, UiInsets())
            accessibility?.setWindowMetrics(UiRect(value.x.toFloat(), value.y.toFloat(), value.width.toFloat(), value.height.toFloat()),
                value.scale, value.focused, screenOriginKnown = value.originKnown)
            accessibility?.update(ui.semantics()) { request -> ui.performAccessibilityAction(request).also { if (it) forceDraw = true } }
            if (forceDraw || animated || changed || composition != ui.compositionCount || layout != ui.layoutCount) {
                ui.draw(GraphicsCanvas(device.beginFrame(ui.theme.colors.surface), { window?.resolveImage(it) }, ui.theme.colors.surfaceContainer), seconds)
                device.present(); forceDraw = device.lastFrame != WgpuFrame.Presented
            }
        }
    }
    private fun release() {
        closeRequested.store(1); closing = true
        fun dispose(block: () -> Unit) { try { block() } catch (error: Throwable) { fail(error) } }
        dispose { window?.saveStateBeforeClose() }
        dispose { scene?.close() }
        dispose { imageResources?.stop() }
        fun pump() { dispose { dispatcher?.drain() }; dispose { native.pump() }; desktopSleep(1u) }
        val captureHost = capture; capture = null
        dispose { captureHost?.dispose() }
        val captureJoin = dispatcher?.let { queue -> captureHost?.let { value ->
            CoroutineScope(queue).launch { try { value.closeAndJoin() } catch (error: Throwable) { fail(error) } }
        } }
        while (captureJoin != null && !captureJoin.isCompleted) pump()
        dispose { lifecycle.moveTo(LifecycleState.Destroyed) }
        dispose { accessibility?.close() }; accessibility = null
        dispose { webHost?.dispose() }; webHost = null
        val system = services; services = null; dispose { system?.close() }
        val parents = parentRequests.values.toList(); parentRequests.clear(); parents.forEach { it.cancel(CancellationException("Window closed")) }
        dispose { bindings?.close() }; bindings = null
        dispose { scope?.cancel() }
        val ownerJob = scope?.coroutineContext?.get(Job)
        while (ownerJob != null && !ownerJob.isCompleted) pump()
        while (system?.hasPending == true) pump()
        val sceneJoin = dispatcher?.let { queue -> scene?.let { value ->
            CoroutineScope(queue).launch { try { value.closeAndJoin() } catch (error: Throwable) { fail(error) } }
        } }
        while (sceneJoin != null && !sceneJoin.isCompleted) pump()
        val images=imageResources;imageResources=null
        val imageJoin=dispatcher?.let{queue->images?.let{owner->CoroutineScope(queue).launch{try{owner.closeAndJoin()}catch(error:Throwable){fail(error)}}}}
        while(imageJoin!=null&&!imageJoin.isCompleted)pump()
        val webJoin = dispatcher?.let { queue -> window?.webViews?.let { value ->
            CoroutineScope(queue).launch { try { value.closeAndJoin() } catch (error: Throwable) { fail(error) } }
        } }
        while (webJoin != null && !webJoin.isCompleted) pump()
        dispose { window?.clearImageCache() }
        dispose { controller?.close() }; controller = null
        dispose { textInput?.close() }; textInput = null
        dispose { input.close() }
        dispose { if (created) application.closed() }
        var graphicsReleased = false
        dispose { closeGraphics(); graphicsReleased = true }
        dispose { text?.close() }; text = null
        var released = false
        if (graphicsReleased) dispose { native.releaseSurface(); released = true }
        var closed = false
        if (released) dispose { native.close(); closed = true }
        if (closed) {
            while (!native.finished()) pump()
            dispose { dispatcher?.drain() }
            dispose { dispatcher?.close() }; dispatcher = null
            dispose { native.unref() }
        }
        scene = null; window = null; scope = null
    }
}
