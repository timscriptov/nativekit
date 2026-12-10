@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.coroutines.DelicateCoroutinesApi::class, com.mcal.io.NativeStorageHostApi::class)
package com.mcal.capture.android

import com.mcal.capture.*
import com.mcal.capture.engine.NativeCaptureEngine
import com.mcal.io.nativeFilePath
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import platform.android.ALooper_forThread

@RequiresOptIn("NativeKit's Android window host installs this device owner; application capture uses window.capture")
public annotation class AndroidCaptureHostApi

/** One window's native devices and system permission requests. The application sees CaptureProvider. */
@AndroidCaptureHostApi
public class AndroidCaptureFactory(
    activity: COpaquePointer,
    private val owner: CoroutineScope,
    dispatcher: CoroutineDispatcher,
    private val changed: (layout: Boolean) -> Unit = {},
) : CaptureFactory {
    private val permissions = run {
        requireNotNull(owner.coroutineContext[Job]) { "Capture needs an owning Job" }
        AndroidCapturePermissions(activity, dispatcher)
    }
    private val looper = checkNotNull(ALooper_forThread())
    private val resources = mutableSetOf<NativeCapture>()
    private var active = false
    private var closed = false
    private var next = 0L
    private val features = try { permissions.features() } catch (error: Throwable) { permissions.dispose(); throw error }
    private val enabled = features ushr 16 and 3
    override val captureCapabilities: CaptureCapabilities = CaptureCapabilities(
        photo = enabled and features and 1 != 0,
        audio = enabled and features and 2 != 0,
        video = enabled and features and 3 == 3,
        pause = enabled and features and 2 != 0,
        videoPause = enabled and features and 3 == 3,
        flip = enabled and features and 1 != 0 && features and 12 == 12,
    )
    private fun alive() {
        check(!closed && ALooper_forThread() == looper) { "Capture factory belongs to its Android window looper" }
        check(owner.isActive) { "Capture window is closed" }
        if (!active) throw CaptureException(CaptureErrorCode.Inactive, "Capture window is not visible")
    }
    override suspend fun prepareCapture(camera: Boolean, audio: Boolean, rearCamera: Boolean) {
        alive()
        if (camera && !captureCapabilities.photo || audio && !captureCapabilities.audio)
            throw CaptureException(CaptureErrorCode.Unsupported, "Capture device is unavailable or not enabled for this application")
        val mask = (if (camera) 1 else 0) or (if (audio) 2 else 0)
        if (mask != 0) permissions.request(mask)
        alive()
    }
    /** PCM input needs the microphone grant, independently of optional file encoders. */
    public suspend fun requestMicrophoneAccess() {
        alive()
        if (enabled and 2 == 0) throw CaptureException(CaptureErrorCode.Configuration, "Microphone access is not enabled for this application")
        permissions.request(2)
        alive()
    }
    override fun recordingExtension(kind: CaptureKind): String = if (kind == CaptureKind.VOICE) "m4a" else "mp4"
    override fun camera(rear: Boolean): CameraPreview {
        alive(); check(captureCapabilities.photo)
        return create(0u, null, null, rear)
    }
    override fun record(output: CaptureOutput, request: CaptureRequest): CaptureRecording {
        alive()
        check(captureCapabilities.audio)
        if (request.kind != CaptureKind.VOICE) check(captureCapabilities.video)
        return create(if (request.kind == CaptureKind.VOICE) 1u else 2u,
            output.fileSystem.nativeFilePath(output.path), output.path, request.rearCamera)
    }
    override suspend fun jpeg(frame: VideoFrame): ByteArray = withContext(Dispatchers.Default) { NativeCaptureEngine.instance.jpeg(frame) }
    private fun create(kind: UInt, path: String?, resultPath: String?, rear: Boolean): NativeCapture {
        check(next < Long.MAX_VALUE)
        val resource = "nativekit:capture/${hashCode()}/${++next}"
        return NativeCapture(NativeCaptureEngine.instance, owner, kind, path, resultPath, rear, permissions.rotation(), resource,
            { permissions.rotation() }, changed, { resources.remove(it) }).also { resources += it }
    }
    override fun frame(resource: String): VideoFrame? = resources.firstNotNullOfOrNull { it.frame.value?.takeIf { frame -> frame.resource == resource } }

    public fun setActive(value: Boolean) {
        if (closed) return
        check(ALooper_forThread() == looper)
        active = value
        if (!value) resources.toList().forEach { it.cancel() }
        permissions.active(value)
    }
    /** Cancels devices immediately; the window scope awaits their asynchronous finalizers. */
    public fun dispose() {
        if (closed) return
        check(ALooper_forThread() == looper); closed = true; active = false
        resources.toList().forEach { it.cancel() }; permissions.dispose()
    }
}

private class NativeCapture(
    private val engine: NativeCaptureEngine, owner: CoroutineScope, private val kind: UInt,
    private val path: String?, private val resultPath: String?, rear: Boolean, rotation: Int, private val resource: String,
    private val displayRotation: () -> Int, private val changed: (Boolean) -> Unit,
    private val released: (NativeCapture) -> Unit,
) : CameraPreview, CaptureRecording {
    private val ownerContext = owner.coroutineContext.minusKey(Job)
    private val looper = ALooper_forThread()
    private val mutableFrame = MutableStateFlow<VideoFrame?>(null)
    override val frame: StateFlow<VideoFrame?> = mutableFrame.asStateFlow()
    private val mutableError = MutableStateFlow<String?>(null)
    override val error: StateFlow<String?> = mutableError.asStateFlow()
    private val mutableProgress = MutableStateFlow(ClipProgress())
    override val progress: StateFlow<ClipProgress> = mutableProgress.asStateFlow()
    private val handle = engine.open(kind, path, rear, rotation)
    private var cancelled = false
    private var currentRotation = rotation
    private val job = owner.launch(start = CoroutineStart.ATOMIC) {
        try {
            while (true) {
                ensureActive()
                val progress = engine.progress(handle)
                val previous = mutableProgress.value
                mutableProgress.value = progress
                if (progress.error != null) { mutableError.value = progress.error; changed(true) }
                else if (progress != previous) changed(true)
                if (kind != 1u && progress.error == null && !progress.finished) {
                    val nextRotation = displayRotation()
                    if (nextRotation != currentRotation) { engine.rotation(handle, nextRotation); currentRotation = nextRotation }
                    val old = mutableFrame.value
                    engine.frame(handle, old?.serial ?: 0, resource)?.let { frame ->
                        mutableFrame.value = frame; changed(old == null || old.width != frame.width || old.height != frame.height)
                    }
                }
                delay(50)
            }
        } catch (error: CancellationException) { throw error }
        catch (error: Throwable) {
            mutableError.value = error.message ?: "Capture failed"
            mutableProgress.value = mutableProgress.value.copy(error = mutableError.value)
            changed(true)
            awaitCancellation()
        } finally {
            withContext(NonCancellable) {
                try { withContext(Dispatchers.Default) { engine.close(handle) } }
                finally { mutableFrame.value = null; released(this@NativeCapture); changed(true) }
            }
        }
    }
    fun cancel() {
        check(ALooper_forThread() == looper)
        if (cancelled) return
        cancelled = true; engine.cancel(handle); mutableFrame.value = null; job.cancel()
    }
    override suspend fun closeAndJoin() { withContext(NonCancellable + ownerContext) { this@NativeCapture.cancel(); job.join() } }
    override fun pause(paused: Boolean) { check(!cancelled && ALooper_forThread() == looper); engine.pause(handle, paused) }
    override suspend fun finish(): RecordedClip {
        check(!cancelled && kind != 0u)
        try { return withContext(Dispatchers.Default) {
            engine.finish(handle, checkNotNull(resultPath), if (kind == 1u) "audio/mp4" else "video/mp4")
        } }
        finally { closeAndJoin() }
    }
}
