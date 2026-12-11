@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, com.mcal.webview.WebViewHostApi::class)
package com.mcal.platform.android

import com.mcal.storage.AndroidSecretStorage
import com.mcal.storage.AndroidSecretStorageHostApi
import com.mcal.input.InputDispatcher
import com.mcal.capture.android.AndroidCaptureFactory
import com.mcal.capture.android.AndroidCaptureHostApi
import com.mcal.capture.CaptureException
import com.mcal.capture.CaptureErrorCode
import com.mcal.io.AndroidStorage
import com.mcal.io.AndroidStorageHostApi
import com.mcal.audio.AudioHostApi
import com.mcal.audio.AudioException
import com.mcal.audio.AudioFailure
import com.mcal.audio.android.AndroidAudio
import com.mcal.lifecycle.*
import com.mcal.platform.*
import com.mcal.rhi.*
import com.mcal.text.*
import com.mcal.ui.geometry.UiInsets
import com.mcal.ui.input.UiInputController
import com.mcal.ui.render.TextEngineUiTextMeasurer
import com.mcal.ui.renderer.GraphicsCanvas
import com.mcal.ui.runtime.UiScene
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import platform.android.*
import platform.posix.CLOCK_MONOTONIC
import platform.posix.clock_gettime
import platform.posix.timespec
import kotlin.coroutines.EmptyCoroutineContext
import com.mcal.webview.WebViewHostKind

/** Used by the generated NativeActivity entrypoint, never by commonMain application code. */
@OptIn(AndroidStorageHostApi::class,AndroidSecretStorageHostApi::class)
public object NativeKitAndroid {
    public fun start(activity: COpaquePointer, application: NativeKitApplication) {
        try {
            val identity=application.requireIdentity()
            AndroidStorage.initialize(activity);AndroidSecretStorage.initialize(activity)
            AndroidWindowHost(activity,application,identity).start()
        }
        catch (error: Throwable) {
            androidLog(error.stackTraceToString())
            ANativeActivity_finish(activity.reinterpret())
        }
    }
}

@OptIn(AndroidCaptureHostApi::class, AudioHostApi::class)
private class AndroidWindowHost(private val activity: COpaquePointer, private val application: NativeKitApplication,private val identity:ApplicationIdentity) {
    private var imageResources:WindowImageResources?=null
    private var startup:Job?=null
    private val host: AndroidActivity
    private val input = InputDispatcher()
    private val translator = AndroidInputTranslator(input)
    private val lifecycle = Lifecycle()
    private var scope: CoroutineScope? = null
    private var window: ApplicationWindow? = null
    private var scene: UiScene? = null
    private var controller: UiInputController? = null
    private var text: TextEngine? = null
    private var textInput: AndroidTextInput? = null
    private var capture: AndroidCaptureFactory? = null
    private var services: AndroidSystemServices? = null
    private var audioFocus: AndroidAudioFocus? = null
    private var accessibility: AndroidAccessibility? = null
    private var webViewHost: PlatformWebViewHost? = null
    private var device: WgpuGraphicsDevice? = null
    private var surface: COpaquePointer? = null
    private var resumed = false
    private var focused = false
    private var destroyed = false
    private var created = false
    private var forceDraw = true
    private var lastFrame = 0L
    private var size = Triple(0, 0, 0f)

    init {
        host = AndroidActivity(activity, { kind, value, code -> event(kind, value, code) },
            ::nativeInput, { nanos -> frame(nanos) })
    }
    fun start() {
        try {
            val dispatcher = AndroidUiDispatcher.main()
            val ownerScope = CoroutineScope(SupervisorJob() + dispatcher +
                CoroutineExceptionHandler { _, error -> androidLog(error.stackTraceToString()) })
            scope = ownerScope
            val fonts = listOf("Inter.ttf", "JetBrainsMono-Regular.ttf", "NotoSerif.ttf",
                "NotoSansArabic.ttf", "NotoSansHebrew.ttf").map { name ->
                host.readAsset("fonts/$name")
            }
            val fontEngine = NativeTextEngine.open(fonts, libraryPath = "libnativekit_runtime.so")
            text = fontEngine
            val editing = AndroidTextInput(activity) { forceDraw = true; schedule() }
            textInput = editing
            editing.setActive(false)
            val ui = UiScene(TextEngineUiTextMeasurer(fontEngine) { size.third.takeIf { it > 0f } ?: 1f }, editing)
            scene = ui
            accessibility = AndroidAccessibility(activity, ui) { forceDraw = true; schedule() }
            val devices = AndroidCaptureFactory(activity, ownerScope, dispatcher) { layout ->
                if (layout) { window?.clearImageCache(); ui.invalidate() }
                forceDraw = true; schedule()
            }
            capture = devices
            val system = AndroidSystemServices(activity, dispatcher); services = system
            audioFocus = AndroidAudioFocus(activity, dispatcher)
            val looper = checkNotNull(ALooper_forThread())
            val webHost = PlatformWebViewHost(WebViewHostKind.AndroidActivity, activity.rawValue.toLong(),
                dispatcher = dispatcher, scale = { host.density() },
                checkThread = { check(ALooper_forThread() == looper) { "Web views belong to the Android main looper" } })
            webViewHost = webHost
            startup=ownerScope.launch(start=CoroutineStart.UNDISPATCHED) {
                try {
                    val images=WindowImageResources(ownerScope,lifecycle,identity);imageResources=images
                    images.open()
                    if(destroyed){images.closeAndJoin();return@launch}
                    val appWindow = ApplicationWindow(ui, input, ownerScope, lifecycle, devices,
                        system = system,
                        webViewHost = webHost,
                        imageResources = imageResources,
                        prepareAudio = { AndroidAudio.initialize(activity) },
                        requestAudioInput = {
                            try { devices.requestMicrophoneAccess() }
                            catch (error: CaptureException) {
                                val code = when (error.code) {
                                    CaptureErrorCode.PermissionDenied, CaptureErrorCode.PermissionBlocked -> AudioFailure.PermissionDenied
                                    CaptureErrorCode.Inactive, CaptureErrorCode.Interrupted -> AudioFailure.Interrupted
                                    CaptureErrorCode.Unsupported, CaptureErrorCode.Configuration -> AudioFailure.Unsupported
                                    else -> AudioFailure.Backend
                                }
                                throw AudioException(code, error.message ?: "Android microphone access failed", error)
                            }
                        }) {
                        dispatcher.dispatch(EmptyCoroutineContext, Runnable { if (!destroyed) host.finish() })
                    }
                    window = appWindow
                    controller = UiInputController(ui, input, onBack = {
                        if (!ui.dismissModal() && !appWindow.onBack()) appWindow.close()
                    })
                    if(lifecycle.state.value==LifecycleState.Initialized)lifecycle.moveTo(LifecycleState.Created)
                    created = true
                    application.create(appWindow)
                    forceDraw=true;schedule()
                }catch(error:CancellationException){throw error}
                catch(error:Throwable){androidLog(error.stackTraceToString());host.finish()}
            }
        } catch (error: Throwable) {
            androidLog(error.stackTraceToString())
            host.finish()
        }
    }
    private fun schedule() { if (resumed && !destroyed && surface != null) host.schedule() }
    private fun detach() {
        translator.focus(false)
        surface = null; size = Triple(0, 0, 0f); forceDraw = true
        val old = device; device = null; old?.close()
    }
    private fun attach(value: COpaquePointer) {
        detach()
        val width = ANativeWindow_getWidth(value.reinterpret())
        val height = ANativeWindow_getHeight(value.reinterpret())
        if (width <= 0 || height <= 0) { surface = value; schedule(); return }
        val density = host.density()
        translator.scale = density
        val fonts = checkNotNull(text)
        val gpu = NativeWgpuContext.open(width, height, density,
            WgpuSurface(WgpuSurface.Kind.Android, window = value.rawValue.toLong().toULong()),
            libraryPath = "libnativekit_runtime.so")
        device = try { WgpuGraphicsDevice(gpu, fonts) } catch (error: Throwable) { gpu.close(); throw error }
        surface = value
        schedule()
    }
    fun event(kind: Int, value: COpaquePointer?, code: Int) {
        if (destroyed) return
        try {
            when (kind) {
                1 -> { capture?.setActive(true); lifecycle.moveTo(LifecycleState.Started) }
                2 -> { resumed = true; textInput?.setActive(focused); lastFrame = 0L; forceDraw = true
                    lifecycle.moveTo(LifecycleState.Resumed); schedule() }
                3 -> { textInput?.setActive(false); resumed = false; translator.focus(false); lifecycle.moveTo(LifecycleState.Started) }
                4 -> { lifecycle.moveTo(LifecycleState.Created); capture?.setActive(false) }
                5 -> close()
                6 -> { focused = code != 0; textInput?.setActive(focused && resumed); translator.focus(focused); forceDraw = true; schedule() }
                7 -> value?.let(::attach)
                8 -> { forceDraw = true; schedule() }
                9 -> detach()
                10 -> { scene?.invalidateFontMetrics(); forceDraw = true; schedule() }
                11 -> translator.focus(false)
                12 -> { forceDraw = true; frame(monotonicNanos(), redraw = true) }
                13 -> { device?.clearContentCaches(); window?.clearImageCache(); scene?.invalidateFontMetrics()
                    window?.onMemoryPressure?.invoke(); forceDraw = true; schedule() }
            }
        } catch (error: Throwable) {
            androidLog(error.stackTraceToString()); host.finish()
        }
    }
    fun nativeInput(raw: COpaquePointer): Int {
        if (destroyed || !resumed || !focused || scene == null) return 0
        return try {
            val event = raw.reinterpret<cnames.structs.AInputEvent>()
            val device = AInputEvent_getDeviceId(event)
            val source = AInputEvent_getSource(event)
            val handled = when (AInputEvent_getType(event)) {
                1 -> textInput?.key(event) == true || translator.key(device, source, AKeyEvent_getKeyCode(event), AKeyEvent_getAction(event),
                    AKeyEvent_getMetaState(event), AKeyEvent_getScanCode(event), AKeyEvent_getRepeatCount(event), textInput?.ownsEditing == true)
                2 -> {
                    val pointers = (0 until AMotionEvent_getPointerCount(event).toInt()).map { i ->
                        AndroidPointer(AMotionEvent_getPointerId(event, i.toULong()).toLong(),
                            AMotionEvent_getX(event, i.toULong()), AMotionEvent_getY(event, i.toULong()),
                            AMotionEvent_getPressure(event, i.toULong()), AMotionEvent_getToolType(event, i.toULong()))
                    }
                    val axes = if (source and 0x1000010 == 0x1000010) (0..47).associateWith {
                        AMotionEvent_getAxisValue(event, it, 0u)
                    } else mapOf(9 to AMotionEvent_getAxisValue(event, 9, 0u), 10 to AMotionEvent_getAxisValue(event, 10, 0u))
                    translator.motion(AndroidMotion(device, source, AMotionEvent_getAction(event),
                        AMotionEvent_getButtonState(event), AMotionEvent_getMetaState(event), pointers, axes))
                }
                else -> false
            }
            forceDraw = true; schedule()
            if (handled) 1 else 0
        } catch (error: Throwable) { androidLog(error.stackTraceToString()); 0 }
    }
    fun frame(nanos: Long, redraw: Boolean = false) {
        if (destroyed || !resumed && !redraw) return
        try {
            webViewHost?.pump()
            val native = surface ?: return
            val width = ANativeWindow_getWidth(native.reinterpret())
            val height = ANativeWindow_getHeight(native.reinterpret())
            if (width > 0 && height > 0) {
                if (device == null) attach(native)
                val graphics = device ?: return
                val ui = scene ?: return
                val density = host.density()
                textInput?.scale = density
                translator.scale = density
                if (size != Triple(width, height, density)) {
                    graphics.resize(width, height, density); size = Triple(width, height, density); forceDraw = true
                }
                val dt = if (lastFrame == 0L) 1f / 60 else ((nanos - lastFrame) / 1e9f).coerceIn(0f, .05f)
                lastFrame = nanos
                val previousComposition = ui.compositionCount; val previousLayout = ui.layoutCount
                val animated = ui.needsAnimationFrame || controller?.needsFrame == true || ui.isPointerActive
                val changed = controller?.update(dt) == true
                val insets = memScoped {
                    val out = host.insets(width, height)
                    UiInsets(out[0].coerceIn(0, width) / density, out[1].coerceIn(0, height) / density,
                        out[2].coerceIn(0, width) / density, out[3].coerceIn(0, height) / density)
                }
                ui.withHostFrame {
                    ui.prepare(width / density, height / density, insets)
                    accessibility?.update(density)
                    if (forceDraw || animated || changed || previousComposition != ui.compositionCount || previousLayout != ui.layoutCount) {
                        ui.draw(GraphicsCanvas(graphics.beginFrame(ui.theme.colors.surface),
                            { window?.resolveImage(it) }, ui.theme.colors.surfaceContainer), dt)
                        graphics.present()
                        forceDraw = graphics.lastFrame != WgpuFrame.Presented
                    }
                }
            }
        } catch (error: Throwable) { androidLog(error.stackTraceToString()); host.finish() }
        schedule()
    }
    private fun close() {
        destroyed = true; resumed = false
        fun release(block: () -> Unit) { try { block() } catch (error: Throwable) { androidLog(error.stackTraceToString()) } }
        release { window?.saveStateBeforeClose() }
        release { startup?.cancel() }
        release { scene?.close() }
        release { imageResources?.stop() }
        release { lifecycle.moveTo(LifecycleState.Destroyed) }
        release { webViewHost?.dispose() }; webViewHost = null
        release { accessibility?.close() }; accessibility = null
        release { audioFocus?.close() }; audioFocus = null
        val system = services; services = null
        release { system?.close() }
        release { scope?.cancel() }
        release { capture?.dispose() }; capture = null
        release { scene?.focus(null) }
        release { textInput?.dispose() }; textInput = null
        release { controller?.close() }; controller = null
        release { detach() }
        release { input.close() }
        val fonts = text; text = null
        val closingImages=imageResources;imageResources=null
        val closingScene = scene
        val webOwner = window?.webViews
        val tasks = scope
        // The native surface must be released before onDestroy returns. App cancellation may
        // suspend, so retain the CPU/font owner until its children finish on the process looper.
        CoroutineScope(AndroidUiDispatcher.main()).launch {
            tasks?.coroutineContext?.get(Job)?.join()
            try { closingScene?.closeAndJoin() } catch (error: Throwable) { androidLog(error.stackTraceToString()) }
            try { closingImages?.closeAndJoin() } catch (error:Throwable) { androidLog(error.stackTraceToString()) }
            try { webOwner?.closeAndJoin() } catch (error: Throwable) { androidLog(error.stackTraceToString()) }
            try { system?.awaitClosed() } catch (error: Throwable) { androidLog(error.stackTraceToString()) }
            release { fonts?.close() }
            release { if (created) application.closed() }
        }
        release { window?.clearImageCache() }
        window = null; scene = null; scope = null
    }
}
private fun monotonicNanos(): Long = memScoped {
    val now = alloc<timespec>()
    check(clock_gettime(CLOCK_MONOTONIC, now.ptr) == 0)
    now.tv_sec * 1_000_000_000L + now.tv_nsec
}
