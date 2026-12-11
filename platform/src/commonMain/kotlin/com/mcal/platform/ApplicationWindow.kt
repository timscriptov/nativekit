package com.mcal.platform

import com.mcal.input.InputDispatcher
import com.mcal.capture.*
import com.mcal.audio.AudioOwner
import com.mcal.audio.AudioHostApi
import com.mcal.media.MediaOwner
import com.mcal.media.MediaHostApi
import com.mcal.lifecycle.Lifecycle
import com.mcal.lifecycle.LifecycleOwner
import com.mcal.ui.InternalUiApi
import com.mcal.ui.runtime.Composable
import com.mcal.ui.renderer.UiPixels
import com.mcal.ui.runtime.UiScene
import com.mcal.ui.runtime.UiCompositionOwner
import com.mcal.savedstate.SavedStateRegistry
import kotlinx.coroutines.CoroutineScope
import com.mcal.webview.*
import kotlin.coroutines.EmptyCoroutineContext

/** Application code and its screen belong in commonMain. The SDK owns the native window. */
public interface NativeKitApplication {
    /** Generated launchers supply this fallback; manual hosts must provide a stable identity. */
    public val identity:ApplicationIdentity? get()=null
    public fun create(window: ApplicationWindow)
    public fun closed() {}
}

/** One activity/window owner, retained while its rendering surface is replaced. */
@OptIn(AudioHostApi::class, MediaHostApi::class, WebViewHostApi::class, InternalUiApi::class)
public class ApplicationWindow internal constructor(
    @InternalUiApi public val scene: UiScene,
    public val input: InputDispatcher,
    scope: CoroutineScope,
    override val lifecycle: Lifecycle,
    private val captureFactory: CaptureFactory = UnavailableCapture,
    prepareAudio: () -> Unit = {},
    requestAudioInput: suspend () -> Unit = {},
    prepareMedia: () -> Unit = {},
    public val system: SystemServices = UnavailableSystemServices,
    internal val webViewHost: WebViewHost? = null,
    public val savedStateRegistry: SavedStateRegistry = SavedStateRegistry(),
    internal val imageResources:WindowImageResources? = null,
    private val requestClose: () -> Unit,
) : LifecycleOwner {
    /** Pending media opens, decoders and players inherit the window lifetime. */
    public val media: MediaOwner = MediaOwner(scope,lifecycle,prepareRuntime=prepareMedia,audio={ audio })
    /** Shared PCM API with window-owned permissions, microphone visibility and teardown. */
    public val audio: AudioOwner = AudioOwner(scope, lifecycle, prepareAudio, requestAudioInput,
        beforeClose=media::closeAndJoin,checkCanClose=media::checkCloseAllowed)
    /** Window-owned system camera/microphone provider. No application platform adapter is needed. */
    public val capture: CaptureProvider = CaptureProvider(captureFactory)
    public val captureOwner: CaptureOwner = CaptureOwner(CoroutineScope(scope.coroutineContext + audio + media), lifecycle, capture)
    public val webViews: WebViewOwner = webViewHost?.let(::WebViewOwner) ?: WebViewOwner.unavailable()
    public val scope: CoroutineScope = CoroutineScope(scope.coroutineContext + audio + media + captureOwner + webViews + (webViewHost ?: EmptyCoroutineContext) + (imageResources?.context ?: EmptyCoroutineContext))
    private var savedStateSnapshot: String? = null
    init { scene.attachOwner(UiCompositionOwner(lifecycle, this.scope.coroutineContext, savedStateRegistry)) }
    /** Captures the live window state, or its last snapshot after the window closes. */
    public fun saveState(): String = savedStateSnapshot ?: savedStateRegistry.encode()
    internal fun saveStateBeforeClose() { savedStateSnapshot = savedStateRegistry.encode() }
    /** Optional dynamic RGBA sources, e.g. a decoded image or camera frame. */
    public var images: (String) -> UiPixels? = { null }
    public var onBack: () -> Boolean = { false }
    /** Runs on the UI owner after the SDK releases its disposable rendering caches. */
    public var onMemoryPressure: () -> Unit = {}
    private var captureImage: Pair<VideoFrame, UiPixels>? = null
    public fun setContent(content: @Composable () -> Unit): Unit = scene.setComposableContent(content)
    public fun close(): Unit = requestClose()
    internal fun clearImageCache() { captureImage = null }
    internal fun resolveImage(source: String): UiPixels? {
        imageResources?.resolve(source)?.let { return it }
        images(source)?.let { return it }
        val frame = captureFactory.frame(source)
        if (frame == null) {
            if (captureImage?.first?.resource == source) captureImage = null
            return null
        }
        captureImage?.takeIf { it.first === frame }?.let { return it.second }
        return UiPixels(frame.width, frame.height, frame.rgba, frame.serial).also { captureImage = frame to it }
    }
}

private object UnavailableCapture : CaptureFactory {
    override val captureCapabilities = CaptureCapabilities()
    override fun camera(rear: Boolean): CameraPreview = unavailable()
    override suspend fun jpeg(frame: VideoFrame): ByteArray = unavailable()
    override fun record(output: CaptureOutput, request: CaptureRequest): CaptureRecording = unavailable()
    private fun unavailable(): Nothing = throw CaptureException(CaptureErrorCode.Unsupported, "Capture is unavailable in this host")
}
