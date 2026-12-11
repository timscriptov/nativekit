@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class, com.mcal.webview.WebViewHostApi::class, com.mcal.audio.AudioHostApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class, com.mcal.image.ImageHostApi::class)
package com.mcal.platform.desktop

import com.mcal.image.NativeImageRuntime
import com.mcal.input.InputDispatcher
import com.mcal.lifecycle.*
import com.mcal.platform.*
import com.mcal.platform.sdl.*
import com.mcal.rhi.*
import com.mcal.text.*
import com.mcal.ui.geometry.UiInsets
import com.mcal.ui.geometry.UiRect
import com.mcal.ui.input.UiInputController
import com.mcal.ui.render.TextEngineUiTextMeasurer
import com.mcal.ui.renderer.GraphicsCanvas
import com.mcal.ui.runtime.UiScene
import com.mcal.ui.semantics.NativeUiAccessibilityBridge
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import kotlin.concurrent.atomics.AtomicInt
import kotlin.coroutines.EmptyCoroutineContext
import com.mcal.webview.WebViewHostKind

/** Host configuration for the generated launcher; application screens remain commonMain code. */
internal data class DesktopWindowOptions(
    public val title: String = "NativeKit",
    public val width: Int = 1080,
    public val height: Int = 720,
    public val backend: WgpuBackend = WgpuBackend.Auto,
    public val software: Boolean = false,
    public val resourcesDirectory: String? = null,
    public val runtimePath: String? = null,
)

internal object DesktopRunner {
    private val running = AtomicInt(0)
    private val nextWindow = AtomicInt(0)
    fun windowGeneration(): Long {
        val value = nextWindow.fetchAndAdd(1) + 1
        check(value > 0) { "Desktop accessibility window IDs exhausted" }
        return value.toLong()
    }
    fun run(application: NativeKitApplication, options: DesktopWindowOptions) {
        exclusive { DesktopWindowHost(application, options).run() }
    }
    fun <T> exclusive(block: () -> T): T {
        check(running.compareAndSet(0, 1)) { "A NativeKit desktop event loop is already running" }
        try { return block() }
        finally { running.store(0) }
    }
}

internal class DesktopWindowHost(private val application: NativeKitApplication, private val options: DesktopWindowOptions) {
    private val identity=application.requireIdentity()
    private var imageResources:WindowImageResources?=null
    private var sdlOwner: Sdl? = null
    internal val sdl: Sdl get() = checkNotNull(sdlOwner)
    internal var nativeWindow: COpaquePointer? = null
        private set
    private var dispatcher: DesktopUiDispatcher? = null
    private var scope: CoroutineScope? = null
    private val lifecycle = Lifecycle()
    private val input = InputDispatcher()
    private var editing: SdlTextInput? = null
    private var bindings: SdlInput? = null
    private var controller: UiInputController? = null
    private var text: TextEngine? = null
    private var ui: UiScene? = null
    private var window: ApplicationWindow? = null
    private var capture: DesktopCaptureHost? = null
    private var services: DesktopServices? = null
    private var webViewHost: PlatformWebViewHost? = null
    private var accessibility: NativeUiAccessibilityBridge? = null
    private var screenOriginKnown = true
    private var gpu: NativeWgpuContext? = null
    private var device: WgpuGraphicsDevice? = null
    private var failure: Throwable? = null
    private var closing = false
    private val closeRequested = AtomicInt(0)
    private var created = false
    private var forceDraw = true
    private var size = Triple(0, 0, 0f)
    private var logical = 0 to 0
    private var effectiveBackend = options.backend
    private var recoveries = 0
    private var runtime = ""
    internal val capabilities: WgpuCapabilities get() = checkNotNull(gpu).capabilities
    internal fun readPixels(): ByteArray = checkNotNull(gpu).readPixels()
    internal val pixelSize: Pair<Int, Int> get() = size.first to size.second

    fun run() {
        try { initialize(); loop() }
        catch (error: Throwable) { fail(error) }
        finally { release() }
        failure?.let { throw it }
    }
    private fun initialize() {
        require(options.width in 1..8192 && options.height in 1..8192)
        val api = Sdl(); sdlOwner = api
        val queue = DesktopUiDispatcher(api::wake, ::fail); dispatcher = queue
        val ownerScope = CoroutineScope(SupervisorJob() + queue + CoroutineExceptionHandler { _, error -> fail(error) })
        scope = ownerScope
        val native = api.createWindow(options.title, options.width, options.height); nativeWindow = native
        val root = desktopExecutableDirectory()
        val resources = options.resourcesDirectory ?: "$root/resources"
        runtime = options.runtimePath ?: desktopRuntimePath(root)
        val fontBytes = listOf("Inter.ttf", "JetBrainsMono-Regular.ttf", "NotoSerif.ttf", "NotoSansArabic.ttf", "NotoSansHebrew.ttf")
            .map { desktopReadResource("$resources/fonts/$it") }
        val fontEngine = NativeTextEngine.open(fontBytes, libraryPath = runtime); text = fontEngine
        val ime = SdlTextInput(api); editing = ime
        val scene = UiScene(TextEngineUiTextMeasurer(fontEngine) { size.third.takeIf { it > 0f } ?: 1f }, ime)
        ui = scene
        val system = DesktopServices(api, ownerScope, native); services = system
        val surface = api.surface(native)
        screenOriginKnown = surface.kind != WgpuSurface.Kind.Wayland
        val kind = when (surface.kind) {
            WgpuSurface.Kind.Xlib -> WebViewHostKind.LinuxX11Window
            WgpuSurface.Kind.Wayland -> WebViewHostKind.LinuxWaylandSurface
            WgpuSurface.Kind.Win32 -> WebViewHostKind.WindowsWindow
            WgpuSurface.Kind.AppKit -> WebViewHostKind.MacOSView
            else -> error("Desktop surface cannot host system web views")
        }
        val ownerThread = desktopThreadId()
        val webHost = PlatformWebViewHost(kind, surface.window.toLong(), surface.display.toLong(), dispatcher = queue,
            helperLibraryPath = runtime.replace('\\', '/').substringBeforeLast('/', "."),
            scale = { if (kind == WebViewHostKind.MacOSView) 1f else size.third },
            checkThread = { check(desktopThreadId() == ownerThread) { "Web views belong to the window thread" } })
        webViewHost = webHost
        val generation = DesktopRunner.windowGeneration()
        accessibility = NativeUiAccessibilityBridge.open(
            if (surface.kind == WgpuSurface.Kind.Xlib || surface.kind == WgpuSurface.Kind.Wayland) 0uL else surface.window,
            generation, generation, options.title, runtime)
        lateinit var appWindow: ApplicationWindow
        val probe = ownerScope.async {
            // All desktop bundles, including macOS, use the actual text/capture runtime dylib.
            val images=WindowImageResources(ownerScope,lifecycle,identity,imageContext=NativeImageRuntime.context(runtime));imageResources=images
            images.open();ensureActive()
            openDesktopCaptureHost(ownerScope, runtime, { layout ->
                if (layout) scene.invalidateLayout() else scene.invalidateDraw()
                forceDraw = true
            }) { appWindow.audio.acquireInputSession() }
        }
        val selected = memScoped {
            val event = alloc<nk_sdl_event>()
            while (!probe.isCompleted) {
                queue.drain()
                if (api.wait(event.ptr, 10) != 0 && (event.type == 0x100u || event.type == 0x200u && event.window.event.toInt() == 14)) {
                    closing = true; probe.cancel()
                }
                if (closing) probe.cancel()
            }
            if (closing && probe.isCancelled) null else probe.getCompleted()
        } ?: return
        capture = selected
        if (closing) return
        appWindow = ApplicationWindow(scene, input, ownerScope, lifecycle, captureFactory = selected, system = system, webViewHost = webHost, imageResources = imageResources, requestClose = {
            // Avoid reentrant destruction from a pointer/composition callback.
            if (closeRequested.compareAndSet(0, 1))
                queue.dispatch(EmptyCoroutineContext, Runnable { closing = true })
        })
        window = appWindow
        controller = UiInputController(scene, input, onBack = {
            if (!scene.dismissModal() && !appWindow.onBack()) appWindow.close()
        })
        bindings = SdlInput(api, input, scene, system::drop)
        openGraphics()
        api.show(native)
        lifecycle.moveTo(LifecycleState.Created)
        created = true; application.create(appWindow)
        syncState(); draw(1f / 60)
    }
    private fun fail(error: Throwable) {
        val first = failure
        if (first == null) failure = error else if (first !== error) first.addSuppressed(error)
        closing = true
    }
    private fun openGraphics() {
        val native = checkNotNull(nativeWindow)
        val kernel = NativeWgpuContext.open(1, 1, surface = sdl.surface(native), backend = effectiveBackend,
            software = options.software, libraryPath = runtime)
        gpu = kernel
        try { device = WgpuGraphicsDevice(kernel, checkNotNull(text)); resize() }
        catch (error: Throwable) { closeGraphics(); throw error }
    }
    private fun resize() = memScoped {
        val native = checkNotNull(nativeWindow)
        val w = alloc<IntVar>(); val h = alloc<IntVar>(); val pw = alloc<IntVar>(); val ph = alloc<IntVar>()
        sdl.size(native, w.ptr, h.ptr); sdl.pixels(native, pw.ptr, ph.ptr)
        logical = w.value.coerceAtLeast(0) to h.value.coerceAtLeast(0)
        val maximum = checkNotNull(gpu).capabilities.maxTextureSize
        val next = desktopViewport(logical.first, pw.value, ph.value, maximum)
        if (size != next) { checkNotNull(device).resize(next.first, next.second, next.third); size = next; forceDraw = true }
    }
    private fun syncState() {
        val flags = sdl.flags(checkNotNull(nativeWindow))
        val visible = flags and (8u or 64u) == 0u
        val active = visible && flags and 512u != 0u
        capture?.setActive(visible)
        editing?.active(active); bindings?.focus(active)
        lifecycle.moveTo(if (!visible) LifecycleState.Created else if (active) LifecycleState.Resumed else LifecycleState.Started)
        if (!visible && size.first > 0) { device?.resize(0, 0); size = Triple(0, 0, 0f) }
    }
    private fun loop() = memScoped {
        val pending = alloc<nk_sdl_event>()
        var previous = desktopMonotonicMillis()
        while (!closing) {
            dispatcher?.drain()
            if (closing) break
            webViewHost?.pump()
            if ((accessibility?.pollActions() ?: 0) > 0) forceDraw = true
            val now = desktopMonotonicMillis()
            val scene = checkNotNull(ui)
            val animate = scene.needsAnimationFrame || scene.isPointerActive || controller?.needsFrame == true
            val timeout = if (forceDraw) 0 else if (animate) 16 else 50
            if (sdl.wait(pending.ptr, timeout) != 0) {
                var count = 0
                do { event(pending); count++ } while (!closing && count < 256 && sdl.poll(pending.ptr) != 0)
            }
            dispatcher?.drain()
            if (closing) break
            syncState(); bindings?.tick(now)
            val seconds = ((now - previous) / 1000f).coerceIn(0f, .05f); previous = now
            if (lifecycle.state.value.isAtLeast(LifecycleState.Started)) {
                try { resize(); draw(seconds) }
                catch (error: WgpuException) {
                    if (error.status != -4 || ++recoveries > 3) throw error
                    if (options.backend == WgpuBackend.Auto)
                        effectiveBackend = desktopRecoveryBackend(checkNotNull(gpu).capabilities.backend)
                    closeGraphics(recovering = true); openGraphics(); scene.invalidateFontMetrics(); forceDraw = true
                }
            } else desktopSleep(10u)
            // Avoid spinning while an animated scene waits for its next display tick.
            if (animate) desktopSleep(1u)
        }
    }
    private fun event(value: nk_sdl_event) {
        when (value.type) {
            0x100u -> closing = true
            0x200u -> when (value.window.event.toInt()) {
                14 -> closing = true
                11 -> ui?.pointerExit()
                else -> { forceDraw = true; syncState() }
            }
            else -> {
                if (value.type != sdl.wakeEvent) forceDraw = true
                bindings?.event(value, logical.first.toFloat(), logical.second.toFloat(), desktopMonotonicMillis())
            }
        }
    }
    private fun draw(seconds: Float) {
        val scene = checkNotNull(ui); val graphics = checkNotNull(device)
        if (size.first <= 0 || size.second <= 0) return
        val composition = scene.compositionCount; val layout = scene.layoutCount
        val animated = scene.needsAnimationFrame || scene.isPointerActive || controller?.needsFrame == true
        val changed = controller?.update(seconds) == true
        scene.withHostFrame {
            scene.prepare(size.first / size.third, size.second / size.third, UiInsets())
            memScoped {
                val native = checkNotNull(nativeWindow)
                val x = alloc<IntVar>(); val y = alloc<IntVar>(); val top = alloc<IntVar>(); val left = alloc<IntVar>()
                val bottom = alloc<IntVar>(); val right = alloc<IntVar>()
                sdl.position(native, x.ptr, y.ptr)
                if (sdl.borders(native, top.ptr, left.ptr, bottom.ptr, right.ptr) != 0) { top.value = 0; left.value = 0 }
                val coordinateScale = if (checkNotNull(gpu).capabilities.backend == WgpuBackend.Metal) 1f else size.third
                accessibility?.setWindowMetrics(UiRect((x.value + left.value).toFloat(), (y.value + top.value).toFloat(),
                    logical.first.toFloat(), logical.second.toFloat()), coordinateScale,
                    lifecycle.state.value == LifecycleState.Resumed, screenOriginKnown = screenOriginKnown)
            }
            accessibility?.update(scene.semantics()) { request ->
                scene.performAccessibilityAction(request).also { if (it) forceDraw = true }
            }
            if (forceDraw || animated || changed || composition != scene.compositionCount || layout != scene.layoutCount) {
                scene.draw(GraphicsCanvas(graphics.beginFrame(scene.theme.colors.surface), { window?.resolveImage(it) },
                    scene.theme.colors.surfaceContainer), seconds)
                graphics.present(); forceDraw = graphics.lastFrame != WgpuFrame.Presented
            }
        }
    }
    private fun closeGraphics(recovering: Boolean = false) {
        val oldDevice = device; device = null
        val oldKernel = gpu; gpu = null
        var error: Throwable? = null
        try { oldDevice?.close() } catch (failure: Throwable) { error = failure }
        try { oldKernel?.close() } catch (failure: Throwable) { if (error == null) error = failure else error.addSuppressed(failure) }
        size = Triple(0, 0, 0f)
        if (!recovering) error?.let { throw it }
    }
    private fun release() {
        closeRequested.store(1)
        closing = true
        fun dispose(action: () -> Unit) { try { action() } catch (error: Throwable) { fail(error) } }
        dispose { window?.saveStateBeforeClose() }
        dispose { ui?.close() }
        dispose { imageResources?.stop() }
        val captureHost = capture; capture = null
        dispose { captureHost?.dispose() }
        fun pump() {
            dispose { dispatcher?.drain() }
            val api = sdlOwner
            if (api != null) dispose { memScoped { val event = alloc<nk_sdl_event>(); api.wait(event.ptr, 1) } }
            else desktopSleep(1u)
        }
        val captureJoin = dispatcher?.let { queue -> captureHost?.let { value ->
            CoroutineScope(queue).launch { try { value.closeAndJoin() } catch (error: Throwable) { fail(error) } }
        } }
        while (captureJoin != null && !captureJoin.isCompleted) pump()
        dispose { lifecycle.moveTo(LifecycleState.Destroyed) }
        dispose { accessibility?.close() }; accessibility = null
        dispose { webViewHost?.dispose() }; webViewHost = null
        val system = services; services = null
        dispose { system?.close() }
        dispose { bindings?.focus(false); editing?.active(false) }
        dispose { scope?.cancel() }
        // Keep the owner queue and system libraries alive while finalizers suspend/resume.
        val job = scope?.coroutineContext?.get(Job)
        while (job != null && !job.isCompleted) pump()
        while (system?.hasPendingServices == true) pump()
        val sceneJoin = dispatcher?.let { queue -> ui?.let { scene ->
            CoroutineScope(queue).launch { try { scene.closeAndJoin() } catch (error: Throwable) { fail(error) } }
        } }
        while (sceneJoin != null && !sceneJoin.isCompleted) pump()
        val images=imageResources;imageResources=null
        val imageJoin=dispatcher?.let{queue->images?.let{owner->CoroutineScope(queue).launch{try{owner.closeAndJoin()}catch(error:Throwable){fail(error)}}}}
        while(imageJoin!=null&&!imageJoin.isCompleted)pump()
        val webOwner = window?.webViews
        val webJoin = dispatcher?.let { queue -> webOwner?.let { owner ->
            CoroutineScope(queue).launch { try { owner.closeAndJoin() } catch (error: Throwable) { fail(error) } }
        } }
        while (webJoin != null && !webJoin.isCompleted) pump()
        dispose { dispatcher?.drain() }
        dispose { window?.clearImageCache() }
        dispose { ui?.focus(null) }
        dispose { controller?.close() }; controller = null
        dispose { bindings?.close() }; bindings = null
        dispose { editing?.close() }; editing = null
        dispose { input.close() }
        dispose { if (created) application.closed() }
        dispose { closeGraphics() }
        dispose { text?.close() }; text = null
        nativeWindow?.let { native -> dispose { sdl.destroy(native) } }; nativeWindow = null
        dispose { dispatcher?.close() }; dispatcher = null
        dispose { sdlOwner?.close() }; sdlOwner = null
        ui = null; window = null; scope = null
    }
}

internal fun desktopViewport(logicalWidth: Int, pixelsWidth: Int, pixelsHeight: Int, maximum: Int): Triple<Int, Int, Float> {
    val width = pixelsWidth.coerceAtLeast(0); val height = pixelsHeight.coerceAtLeast(0)
    // A native swapchain must match its actual drawable. Browser canvas downsampling
    // cannot be applied here; the separate readback API retains its 64 MiB limit.
    if (width > maximum || height > maximum) throw WgpuResourceLimitException("Native window exceeds the GPU's $maximum pixel dimension limit")
    val scale = if (logicalWidth > 0 && width > 0) width.toFloat() / logicalWidth else 1f
    return Triple(width, height, scale)
}
