@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class, com.mcal.webview.WebViewHostApi::class, com.mcal.audio.AudioHostApi::class, com.mcal.capture.apple.AppleCaptureHostApi::class)
package com.mcal.platform.ios

import com.mcal.input.*
import com.mcal.lifecycle.*
import com.mcal.platform.*
import com.mcal.platform.apple.appleCaptureAudioLease
import com.mcal.capture.apple.AppleCaptureFactory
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
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGPointMake
import platform.Foundation.*
import platform.QuartzCore.CADisplayLink
import platform.UIKit.*
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.posix.*
import com.mcal.webview.WebViewHostKind

/** SDK entrypoint for its generated UIApplication launcher. All methods belong to UIKit's main thread. */
public object NativeKitIOS {
    public fun createController(application: NativeKitApplication): IOSWindowController = IOSWindowController(application)
}

/** The generated UIApplication delegate forwards foreground/background and termination here. */
@ExportObjCClass
public class IOSWindowController private constructor(private val application: NativeKitApplication,private val identity:ApplicationIdentity) : UIViewController(nibName = null, bundle = null) {
    public constructor(application:NativeKitApplication):this(application,application.requireIdentity())
    private var imageResources:WindowImageResources?=null
    private var startup:Job?=null
    private val lifecycleOwner = Lifecycle()
    private val input = InputDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val touchDevice = DeviceId(1)
    private val content = IOSContentView(this)
    private var frameLink: CADisplayLink? = null
    private var text: TextEngine? = null
    private var textInput: IOSTextInput? = null
    private var scene: UiScene? = null
    private var window: ApplicationWindow? = null
    private var capture: AppleCaptureFactory? = null
    private var inputController: UiInputController? = null
    private var webViewHost: PlatformWebViewHost? = null
    private var accessibility: NativeUiAccessibilityBridge? = null
    private var services: IOSSystemServices? = null
    private var gpu: NativeWgpuContext? = null
    private var graphics: WgpuGraphicsDevice? = null
    private var width = 0
    private var height = 0
    private var scale = 1f
    private var created = false
    private var closed = false
    private var active = false
    private var visible = false
    private var focused = false
    private val touches = mutableMapOf<Long, Pair<Float, Float>>()
    private var lastTime = 0.0

    override fun loadView() { view = content }
    override fun viewDidLoad() {
        super.viewDidLoad()
        check(NSThread.isMainThread) { "UIKit host must start on the main thread" }
        startup=scope.launch(start=CoroutineStart.UNDISPATCHED){
            try{initialize()}catch(error:CancellationException){throw error}
            catch(error:Throwable){println(error.stackTraceToString());close()}
        }
    }
    private suspend fun initialize() {
        val fonts = listOf("Inter.ttf", "JetBrainsMono-Regular.ttf", "NotoSerif.ttf", "NotoSansArabic.ttf", "NotoSansHebrew.ttf")
            .map(::readFont)
        val engine = NativeTextEngine.open(fonts); text = engine
        val editing = IOSTextInput(content) {}; textInput = editing
        val ui = UiScene(TextEngineUiTextMeasurer(engine) { scale }, editing); scene = ui
        val generation = IOSAccessibilityIds.next()
        accessibility = NativeUiAccessibilityBridge.open(content.objcPtr().toLong().toULong(), generation, generation, "NativeKit")
        val webHost = PlatformWebViewHost(WebViewHostKind.IOSView, content.objcPtr().toLong(),
            dispatcher = Dispatchers.Main.immediate, checkThread = { check(NSThread.isMainThread) { "Web views belong to the UIKit main thread" } })
        webViewHost = webHost
        val system = IOSSystemServices(this); services = system
        lateinit var owner: ApplicationWindow
        val devices = AppleCaptureFactory(scope, { appleCaptureAudioLease(owner.audio.acquireInputSession()) }, { layout ->
            if (layout) ui.invalidateLayout() else ui.invalidateDraw()
        }); capture = devices
        val images=WindowImageResources(scope,lifecycleOwner,identity);imageResources=images
        images.open()
        if(closed){images.closeAndJoin();return}
        owner = ApplicationWindow(ui, input, scope, lifecycleOwner, captureFactory = devices, system = system, webViewHost = webHost,imageResources = images,
            requestClose = { dispatch_async(dispatch_get_main_queue()) { close() } })
        window = owner
        inputController = UiInputController(ui, input, onBack = {
            if (!ui.dismissModal() && !owner.onBack()) owner.close()
        })
        input.dispatch(InputEvent.Connected(InputDevice(touchDevice, "Touch", DeviceKind.Touch)))
        if(lifecycleOwner.state.value==LifecycleState.Initialized)lifecycleOwner.moveTo(LifecycleState.Created)
        created = true; application.create(owner)
        if(!closed){syncLifecycle();startFrames()}
    }
    override fun viewDidAppear(animated: Boolean) {
        super.viewDidAppear(animated); visible = true; syncLifecycle(); startFrames()
    }
    override fun viewWillDisappear(animated: Boolean) {
        super.viewWillDisappear(animated); visible = false; textInput?.active(false); scene?.focus(null); stopFrames(); syncLifecycle()
    }
    public fun setApplicationActive(value: Boolean) {
        check(NSThread.isMainThread); if (closed) return
        active = value; syncLifecycle()
        textInput?.active(value)
        if (!value) scene?.focus(null)
        if (value && visible) startFrames() else stopFrames()
    }
    private fun syncLifecycle() {
        if (closed) return
        val nextFocus = visible && active
        capture?.setActive(nextFocus)
        if (focused != nextFocus) {
            focused = nextFocus
            if (!focused) {
                for ((id, point) in touches) input.dispatch(InputEvent.Pointer(touchDevice, id, PointerKind.Touch,
                    PointerAction.Cancel, point.first, point.second))
                touches.clear()
            }
            input.dispatch(InputEvent.Focus(focused))
        }
        lifecycleOwner.moveTo(if (!visible) LifecycleState.Created else if (active) LifecycleState.Resumed else LifecycleState.Started)
    }
    private fun startFrames() {
        if (closed || !created || !active || !visible || frameLink != null) return
        frameLink = CADisplayLink.displayLinkWithTarget(this, NSSelectorFromString("nativeKitFrame:"))
            .also { it.addToRunLoop(NSRunLoop.mainRunLoop, NSRunLoopCommonModes) }
    }
    private fun stopFrames() { frameLink?.invalidate(); frameLink = null; lastTime = 0.0 }
    @ObjCAction public fun nativeKitFrame(link: CADisplayLink) {
        try { drawFrame(link) } catch (error: Throwable) { println(error.stackTraceToString()); close() }
    }
    private fun drawFrame(link: CADisplayLink) {
        if (closed || !created || !active || !visible) return
        webViewHost?.pump()
        accessibility?.pollActions()
        val ui = scene ?: return
        val dimensions = content.bounds.useContents { size.width to size.height }
        val density = (content.window?.screen?.scale ?: UIScreen.mainScreen.scale).toFloat().coerceAtLeast(1f)
        val w = (dimensions.first * density).toInt(); val h = (dimensions.second * density).toInt()
        if (w <= 0 || h <= 0) return
        if (gpu == null) {
            val surface = WgpuSurface(WgpuSurface.Kind.UIKit, window = content.objcPtr().toLong().toULong())
            val context = NativeWgpuContext.open(w, h, density, surface, WgpuBackend.Metal)
            gpu = context
            try { graphics = WgpuGraphicsDevice(context, checkNotNull(text)) }
            catch (error: Throwable) { gpu = null; context.close(); throw error }
        }
        val device = checkNotNull(graphics)
        if (width != w || height != h || scale != density) {
            device.resize(w, h, density); width = w; height = h; scale = density
        }
        val seconds = if (lastTime == 0.0) 1f / 60 else (link.timestamp - lastTime).toFloat().coerceIn(0f, .05f)
        lastTime = link.timestamp
        inputController?.update(seconds)
        val insets = content.safeAreaInsets.useContents {
            UiInsets(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat())
        }
        ui.withHostFrame {
            ui.prepare(w / density, h / density, insets)
            val originInWindow = content.convertPoint(CGPointMake(0.0, 0.0), toView = null)
            val originOnScreen = content.window?.convertPoint(originInWindow, toWindow = null) ?: originInWindow
            originOnScreen.useContents {
                accessibility?.setWindowMetrics(UiRect(x.toFloat(), y.toFloat(), w / density, h / density), 1f, active && visible,
                    screenOriginKnown = content.window != null)
            }
            accessibility?.update(ui.semantics(), ui::performAccessibilityAction)
            ui.draw(GraphicsCanvas(device.beginFrame(ui.theme.colors.surface), { window?.resolveImage(it) }, ui.theme.colors.surfaceContainer), seconds)
            device.present()
        }
    }
    internal fun touch(touch: UITouch, action: PointerAction) {
        if (closed || !focused) return
        val point = touch.locationInView(content)
        val pressure = if (touch.maximumPossibleForce > 0.0) (touch.force / touch.maximumPossibleForce).toFloat().coerceIn(0f, 1f) else 0f
        point.useContents {
            val id = touch.objcPtr().toLong(); val location = x.toFloat() to y.toFloat()
            if (action == PointerAction.Up || action == PointerAction.Cancel) touches.remove(id) else touches[id] = location
            input.dispatch(InputEvent.Pointer(touchDevice, id, PointerKind.Touch, action, location.first, location.second, pressure = pressure))
        }
    }
    public fun close() {
        check(NSThread.isMainThread); if (closed) return
        fun release(action: () -> Unit) { try { action() } catch (error: Throwable) { println(error.stackTraceToString()) } }
        active = false; visible = false
        val devices = capture; capture = null
        release { devices?.dispose() }
        closed = true; stopFrames()
        release { window?.saveStateBeforeClose() }
        release { startup?.cancel() }
        release { scene?.close() }
        release { imageResources?.stop() }
        release { accessibility?.close() }; accessibility = null
        release { webViewHost?.dispose() }; webViewHost = null
        val system = services; services = null
        release { system?.close() }
        release { inputController?.close() }; inputController = null; release { input.close() }
        release { textInput?.dispose() }; textInput = null
        val oldImages=imageResources;imageResources=null
        val oldScene = scene; scene = null
        val oldText = text; text = null
        val oldGraphics = graphics; graphics = null
        val oldGpu = gpu; gpu = null
        val webOwner = window?.webViews
        window?.clearImageCache(); window = null
        CoroutineScope(Dispatchers.Main.immediate).launch {
            try { devices?.closeAndJoin() } catch (error: Throwable) { println(error.stackTraceToString()) }
            try { lifecycleOwner.moveTo(LifecycleState.Destroyed) } catch (error: Throwable) { println(error.stackTraceToString()) }
            scope.cancel()
            scope.coroutineContext[Job]?.join()
            try { oldScene?.closeAndJoin() } catch (error: Throwable) { println(error.stackTraceToString()) }
            try { oldImages?.closeAndJoin() } catch (error:Throwable) { println(error.stackTraceToString()) }
            try { webOwner?.closeAndJoin() } catch (error: Throwable) { println(error.stackTraceToString()) }
            try { system?.awaitClosed() } catch (error: Throwable) { println(error.stackTraceToString()) }
            try { if (created) application.closed() } finally {
                try { oldGraphics?.close() } finally {
                    try { oldGpu?.close() } finally { oldText?.close() }
                }
            }
        }
    }
}

private object IOSAccessibilityIds {
    private var next = 0L
    fun next(): Long { check(NSThread.isMainThread && next < Long.MAX_VALUE); return ++next }
}

private class IOSContentView(private val owner: IOSWindowController) : UIView(frame = CGRectMake(0.0, 0.0, 0.0, 0.0)) {
    init { multipleTouchEnabled = true }
    override fun touchesBegan(touches: Set<*>, withEvent: UIEvent?) { touches.filterIsInstance<UITouch>().forEach { owner.touch(it, PointerAction.Down) } }
    override fun touchesMoved(touches: Set<*>, withEvent: UIEvent?) { touches.filterIsInstance<UITouch>().forEach { owner.touch(it, PointerAction.Move) } }
    override fun touchesEnded(touches: Set<*>, withEvent: UIEvent?) { touches.filterIsInstance<UITouch>().forEach { owner.touch(it, PointerAction.Up) } }
    override fun touchesCancelled(touches: Set<*>, withEvent: UIEvent?) { touches.filterIsInstance<UITouch>().forEach { owner.touch(it, PointerAction.Cancel) } }
}

private fun readFont(name: String): ByteArray {
    val bundle = checkNotNull(NSBundle.mainBundle.resourcePath)
    val path = "$bundle/fonts/$name"
    val file = checkNotNull(fopen(path, "rb")) { "NativeKit font is missing: $path" }
    try {
        check(fseek(file, 0, SEEK_END) == 0); val length = ftell(file)
        require(length in 1..32L * 1024 * 1024); check(fseek(file, 0, SEEK_SET) == 0)
        return ByteArray(length.toInt()).also { bytes -> bytes.usePinned {
            check(fread(it.addressOf(0), 1u, bytes.size.toULong(), file) == bytes.size.toULong())
        } }
    } finally { fclose(file) }
}
