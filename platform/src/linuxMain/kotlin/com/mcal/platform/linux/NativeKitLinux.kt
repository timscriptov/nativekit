@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
package com.mcal.platform.linux

import com.mcal.input.InputDispatcher
import com.mcal.lifecycle.*
import com.mcal.platform.*
import com.mcal.platform.sdl.*
import com.mcal.rhi.*
import com.mcal.text.*
import com.mcal.ui.geometry.UiInsets
import com.mcal.ui.input.UiInputController
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.renderer.GraphicsCanvas
import com.mcal.ui.runtime.UiScene
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import platform.posix.*
import kotlin.concurrent.atomics.AtomicInt
import kotlin.coroutines.EmptyCoroutineContext

/** Host configuration for the generated launcher; application screens remain commonMain code. */
public data class LinuxWindowOptions(
    public val title: String = "NativeKit",
    public val width: Int = 1080,
    public val height: Int = 720,
    public val backend: WgpuBackend = WgpuBackend.Auto,
    public val software: Boolean = false,
    public val resourcesDirectory: String? = null,
    public val runtimePath: String? = null,
)

public object NativeKitLinux {
    private val running = AtomicInt(0)
    /** Owns the process window/event loop until close, then awaits application cancellation. */
    public fun run(application: NativeKitApplication, options: LinuxWindowOptions = LinuxWindowOptions()) {
        check(running.compareAndSet(0, 1)) { "A NativeKit Linux event loop is already running" }
        try { LinuxWindowHost(application, options).run() }
        finally { running.store(0) }
    }
}

internal class LinuxWindowHost(private val application: NativeKitApplication, private val options: LinuxWindowOptions) {
    private var sdlOwner: Sdl? = null
    internal val sdl: Sdl get() = checkNotNull(sdlOwner)
    internal var nativeWindow: COpaquePointer? = null
        private set
    private var dispatcher: LinuxUiDispatcher? = null
    private var scope: CoroutineScope? = null
    private val lifecycle = Lifecycle()
    private val input = InputDispatcher()
    private var editing: LinuxTextInput? = null
    private var bindings: LinuxInput? = null
    private var controller: UiInputController? = null
    private var text: TextEngine? = null
    private var ui: UiScene? = null
    private var window: ApplicationWindow? = null
    private var gpu: NativeWgpuContext? = null
    private var device: WgpuGraphicsDevice? = null
    private var failure: Throwable? = null
    private var closing = false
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
        val queue = LinuxUiDispatcher(api::wake, ::fail); dispatcher = queue
        val ownerScope = CoroutineScope(SupervisorJob() + queue + CoroutineExceptionHandler { _, error -> fail(error) })
        scope = ownerScope
        val native = api.createWindow(options.title, options.width, options.height); nativeWindow = native
        val root = executableDirectory()
        val resources = options.resourcesDirectory ?: "$root/resources"
        runtime = options.runtimePath ?: "$root/lib/libnativekit_runtime.so"
        val fontBytes = listOf("Inter.ttf", "JetBrainsMono-Regular.ttf", "NotoSerif.ttf", "NotoSansArabic.ttf", "NotoSansHebrew.ttf")
            .map { readResource("$resources/fonts/$it") }
        val fontEngine = NativeTextEngine.open(fontBytes, libraryPath = runtime); text = fontEngine
        val ime = LinuxTextInput(api); editing = ime
        val scene = UiScene(UiTextMeasurer { value, style ->
            fontEngine.layout(value, TextStyle(size = style.size, family = style.fontFamily ?: "sans",
                weight = if (style.emphasized) 700 else 400, italic = style.italic)).use { it.metrics.width }
        }, ime)
        ui = scene
        val appWindow = ApplicationWindow(scene, input, ownerScope, lifecycle, requestClose = {
            // Avoid reentrant destruction from a pointer/composition callback.
            queue.dispatch(EmptyCoroutineContext, Runnable { closing = true })
        })
        window = appWindow
        controller = UiInputController(scene, input, onBack = {
            if (!scene.dismissModal() && !appWindow.onBack()) appWindow.close()
        })
        bindings = LinuxInput(api, input, scene)
        openGraphics()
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
        val next = linuxViewport(logical.first, pw.value, ph.value, maximum)
        if (size != next) { checkNotNull(device).resize(next.first, next.second, next.third); size = next; forceDraw = true }
    }
    private fun syncState() {
        val flags = sdl.flags(checkNotNull(nativeWindow))
        val visible = flags and (8u or 64u) == 0u
        val active = visible && flags and 512u != 0u
        editing?.active(active); bindings?.focus(active)
        lifecycle.moveTo(if (!visible) LifecycleState.Created else if (active) LifecycleState.Resumed else LifecycleState.Started)
        if (!visible && size.first > 0) { device?.resize(0, 0); size = Triple(0, 0, 0f) }
    }
    private fun loop() = memScoped {
        val pending = alloc<nk_sdl_event>()
        var previous = monotonicMillis()
        while (!closing) {
            dispatcher?.drain()
            if (closing) break
            val now = monotonicMillis()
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
                    if (options.backend == WgpuBackend.Auto && gpu?.capabilities?.backend == WgpuBackend.Vulkan)
                        effectiveBackend = WgpuBackend.OpenGL
                    closeGraphics(recovering = true); openGraphics(); scene.invalidateFontMetrics(); forceDraw = true
                }
            } else usleep(10000u)
            // Avoid spinning while an animated scene waits for its next display tick.
            if (animate) usleep(1000u)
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
                bindings?.event(value, logical.first.toFloat(), logical.second.toFloat(), monotonicMillis())
            }
        }
    }
    private fun draw(seconds: Float) {
        val scene = checkNotNull(ui); val graphics = checkNotNull(device)
        if (size.first <= 0 || size.second <= 0) return
        val composition = scene.compositionCount; val layout = scene.layoutCount
        val animated = scene.needsAnimationFrame || scene.isPointerActive || controller?.needsFrame == true
        val changed = controller?.update(seconds) == true
        scene.prepare(size.first / size.third, size.second / size.third, UiInsets())
        if (forceDraw || animated || changed || composition != scene.compositionCount || layout != scene.layoutCount) {
            scene.draw(GraphicsCanvas(graphics.beginFrame(scene.theme.colors.surface), { window?.resolveImage(it) },
                scene.theme.colors.surfaceContainer), seconds)
            graphics.present(); forceDraw = graphics.lastFrame != WgpuFrame.Presented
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
        closing = true
        fun dispose(action: () -> Unit) { try { action() } catch (error: Throwable) { fail(error) } }
        dispose { lifecycle.moveTo(LifecycleState.Destroyed) }
        dispose { bindings?.focus(false); editing?.active(false) }
        dispose { scope?.cancel() }
        // Keep the owner queue and system libraries alive while finalizers suspend/resume.
        val job = scope?.coroutineContext?.get(Job)
        while (job != null && !job.isCompleted) { dispose { dispatcher?.drain() }; usleep(1000u) }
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

internal fun monotonicMillis(): Long = memScoped {
    val time = alloc<timespec>(); check(clock_gettime(CLOCK_MONOTONIC, time.ptr) == 0)
    time.tv_sec * 1000L + time.tv_nsec / 1_000_000L
}
internal fun linuxViewport(logicalWidth: Int, pixelsWidth: Int, pixelsHeight: Int, maximum: Int): Triple<Int, Int, Float> {
    val width = pixelsWidth.coerceAtLeast(0); val height = pixelsHeight.coerceAtLeast(0)
    // A native swapchain must match its actual drawable. Browser canvas downsampling
    // cannot be applied here; the separate readback API retains its 64 MiB limit.
    if (width > maximum || height > maximum) throw WgpuResourceLimitException("Native window exceeds the GPU's $maximum pixel dimension limit")
    val scale = if (logicalWidth > 0 && width > 0) width.toFloat() / logicalWidth else 1f
    return Triple(width, height, scale)
}
private fun executableDirectory(): String = memScoped {
    val bytes = allocArray<ByteVar>(4096)
    val count = readlink("/proc/self/exe", bytes, 4096u).toInt()
    check(count in 1..4095) { "Cannot locate NativeKit application resources" }
    bytes.readBytes(count).decodeToString().substringBeforeLast('/')
}
private fun readResource(path: String): ByteArray {
    val file = checkNotNull(fopen(path, "rb")) { "NativeKit resource is missing: $path" }
    try {
        check(fseek(file, 0, SEEK_END) == 0)
        val count = ftell(file); require(count in 1..32L * 1024 * 1024)
        check(fseek(file, 0, SEEK_SET) == 0)
        return ByteArray(count.toInt()).also { bytes -> bytes.usePinned {
            check(fread(it.addressOf(0), 1u, bytes.size.toULong(), file) == bytes.size.toULong()) { "Cannot read NativeKit resource: $path" }
        } }
    } finally { fclose(file) }
}
