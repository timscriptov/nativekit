@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    kotlinx.coroutines.DelicateCoroutinesApi::class, com.mcal.io.BrowserStorageHostApi::class)
package com.mcal.capture.browser

import com.mcal.capture.*
import com.mcal.io.BrowserNewFile
import com.mcal.io.browserNewFile
import com.mcal.io.browserNewFileAvailable
import kotlin.js.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.khronos.webgl.*

@RequiresOptIn("NativeKit's browser window installs this device owner; application capture uses window.capture")
public annotation class BrowserCaptureHostApi

/** Window-owned browser devices. Permission requests and late stream cleanup stay inside the SDK. */
@BrowserCaptureHostApi
public class BrowserCaptureFactory(
    rootId: String, private val owner: CoroutineScope, private val changed: (Boolean) -> Unit = {},
) : CaptureFactory {
    private val host = captureDom(rootId, browserNewFileAvailable()) { changed(true) }
    private val resources = mutableSetOf<BrowserCaptureResource>()
    private var active = false
    private var closed = false
    private var sequence = 0L
    init { requireNotNull(owner.coroutineContext[Job]) { "Capture needs an owning Job" } }
    override val captureCapabilities: CaptureCapabilities get() {
        val bits = host.features
        return CaptureCapabilities(photo = bits and 1 != 0, audio = bits and 2 != 0, video = bits and 4 != 0,
            flip = bits and 8 != 0, pause = bits and 18 == 18, videoPause = bits and 20 == 20)
    }
    private fun alive() {
        check(!closed && owner.isActive) { "Capture window is closed" }
        if (!active) throw CaptureException(CaptureErrorCode.Inactive, "Capture window is not visible")
    }
    override suspend fun prepareCapture(camera: Boolean, audio: Boolean, rearCamera: Boolean) {
        alive()
        val pending = host.prepare(camera, audio, rearCamera)
        val reply = try { pending.promise.await() }
        catch (error: CancellationException) { pending.cancel(); throw error }
        if (reply.code != "ok") throw CaptureException(
            when (reply.code) {
                "PermissionDenied" -> CaptureErrorCode.PermissionDenied
                "Inactive" -> CaptureErrorCode.Inactive
                "Unsupported" -> CaptureErrorCode.Unsupported
                "Configuration" -> CaptureErrorCode.Configuration
                else -> CaptureErrorCode.Device
            }, reply.message)
        alive()
    }
    override fun recordingExtension(kind: CaptureKind): String {
        val mime = host.mime(kind != CaptureKind.VOICE).substringBefore(';')
        return when (mime) {
            "audio/mp4" -> "m4a"
            "video/mp4" -> "mp4"
            "audio/ogg" -> "ogg"
            "audio/webm", "video/webm" -> "webm"
            else -> throw CaptureException(CaptureErrorCode.Unsupported, "Recording container is unavailable")
        }
    }
    override fun camera(rear: Boolean): CameraPreview {
        alive()
        return BrowserPreview(host.take(true, false, rear), resource(), owner, changed, resources::remove)
            .also { if (it.open) resources += it }
    }
    override fun record(output: CaptureOutput, request: CaptureRequest): CaptureRecording {
        alive()
        val video = request.kind != CaptureKind.VOICE
        val mime = host.mime(video)
        if (mime.isEmpty()) throw CaptureException(CaptureErrorCode.Unsupported, "Recording encoder is unavailable")
        return BrowserRecording(host.take(video, true, request.rearCamera), resource(), owner, changed,
            resources::remove, output, mime).also { if (it.open) resources += it }
    }
    private fun resource(): String {
        check(sequence < Long.MAX_VALUE)
        return "nativekit:browser-capture/${hashCode()}/${++sequence}"
    }
    override suspend fun jpeg(frame: VideoFrame): ByteArray {
        require(frame.width in 1..1280 && frame.height in 1..1280 && frame.rgba.size == frame.width * frame.height * 4)
        return encodeJpeg(frame.rgba.toInt8Array(), frame.width, frame.height).await().toByteArray()
    }
    override fun frame(resource: String): VideoFrame? = resources.firstNotNullOfOrNull {
        it.frame.value?.takeIf { value -> value.resource == resource }
    }
    public fun setActive(value: Boolean) {
        if (closed) return
        active = value
        host.active(value)
        if (!value) resources.toList().forEach { it.cancel() }
    }
    /** Stops tracks synchronously; the owning window scope awaits storage and audio cleanup. */
    public fun dispose() {
        if (closed) return
        closed = true; active = false; host.close()
        resources.toList().forEach { it.cancel() }
    }
}

private interface BrowserCaptureResource {
    val frame: StateFlow<VideoFrame?>
    val open: Boolean
    fun cancel()
}
private fun combineFailure(first: Throwable?, next: Throwable): Throwable {
    if (first == null) return next
    if (first !== next) first.addSuppressed(next)
    return first
}
private fun BrowserDevice.ownedFrame(resource: String): VideoFrame? = frame()?.let {
    check(it.width in 1..1280 && it.height in 1..1280 && it.bytes.length == it.width * it.height * 4) { "Invalid camera frame" }
    check(it.serial.isFinite() && it.serial in 1.0..9007199254740991.0) { "Invalid camera frame sequence" }
    VideoFrame(it.width, it.height, it.bytes.toByteArray(), it.serial.toLong(), resource)
}

private class BrowserPreview(
    private val device: BrowserDevice, private val resource: String, owner: CoroutineScope,
    private val changed: (Boolean) -> Unit, released: (BrowserCaptureResource) -> Unit,
) : BrowserCaptureResource, CameraPreview {
    private val ownerContext = owner.coroutineContext.minusKey(Job)
    private val frames = MutableStateFlow<VideoFrame?>(null)
    override val frame: StateFlow<VideoFrame?> = frames.asStateFlow()
    private val errors = MutableStateFlow<String?>(null)
    override val error: StateFlow<String?> = errors.asStateFlow()
    private var cleanupFailure: Throwable? = null
    private val job = owner.launch(start = CoroutineStart.ATOMIC) {
        try {
            while (isActive) {
                ensureActive()
                device.status().error?.let { throw CaptureException(CaptureErrorCode.Device, it) }
                device.ownedFrame(resource)?.let {
                    val old = frames.value; frames.value = it
                    changed(old == null || old.width != it.width || old.height != it.height)
                }
                delay(50)
            }
        } catch (error: CancellationException) { throw error }
        catch (error: Throwable) { errors.value = error.message ?: "Camera failed"; changed(true) }
        finally {
            withContext(NonCancellable) {
                try { device.close().await() }
                catch (error: Throwable) { cleanupFailure = combineFailure(cleanupFailure, error) }
                finally { frames.value = null; released(this@BrowserPreview); changed(true) }
            }
        }
    }
    override val open: Boolean get() = job.isActive
    override fun cancel() {
        try { device.close() } catch (error: Throwable) { cleanupFailure = combineFailure(cleanupFailure, error) }
        finally { frames.value = null; job.cancel() }
    }
    override suspend fun closeAndJoin() { withContext(NonCancellable + ownerContext) {
        this@BrowserPreview.cancel(); job.join(); cleanupFailure?.let { throw it }
    } }
}

private class BrowserRecording(
    private val device: BrowserDevice, private val resource: String, owner: CoroutineScope,
    private val changed: (Boolean) -> Unit, released: (BrowserCaptureResource) -> Unit,
    private val output: CaptureOutput, private val mime: String,
) : BrowserCaptureResource, CaptureRecording {
    private val ownerContext = owner.coroutineContext.minusKey(Job)
    private val frames = MutableStateFlow<VideoFrame?>(null)
    override val frame: StateFlow<VideoFrame?> = frames.asStateFlow()
    private val status = MutableStateFlow(ClipProgress())
    override val progress: StateFlow<ClipProgress> = status.asStateFlow()
    private val started = CompletableDeferred<Unit>()
    private val result = CompletableDeferred<RecordedClip>()
    private var finishing = false
    private var paused = false
    private var cleanupFailure: Throwable? = null
    private val job = owner.launch(start = CoroutineStart.ATOMIC) {
        var file: BrowserNewFile? = null
        try {
            ensureActive()
            val destination = output.fileSystem.browserNewFile(output.path)
            file = destination
            ensureActive()
            device.start(mime)
            if (paused) device.pause(true)
            started.complete(Unit)
            var position = 0L
            coroutineScope {
                val polling = launch {
                    while (isActive) {
                        val value = device.status()
                        value.error?.let { throw CaptureException(CaptureErrorCode.Device, it) }
                        check(value.duration.isFinite() && value.duration in 0.0..9007199254740991.0) { "Invalid recording duration" }
                        val next = ClipProgress(durationMs = value.duration.toLong(), peak = value.peak.coerceIn(0, 32767))
                        val progressChanged = status.value != next
                        status.value = next
                        device.ownedFrame(resource)?.let {
                            val old = frames.value; frames.value = it
                            changed(old == null || old.width != it.width || old.height != it.height)
                        }
                        if (progressChanged) changed(true)
                        delay(50)
                    }
                }
                try {
                    while (true) {
                        val packet = device.read().await()
                        packet.error?.let { throw CaptureException(CaptureErrorCode.Device, it) }
                        if (packet.done) break
                        val bytes = checkNotNull(packet.bytes).toByteArray()
                        check(bytes.size in 1..65536) { "Invalid recording block" }
                        destination.writeAt(position, bytes)
                        position += bytes.size
                    }
                } finally { polling.cancelAndJoin() }
            }
            ensureActive()
            check(finishing && position > 0) { "No media was recorded" }
            destination.commit()
            val duration = device.status().duration.toLong().coerceAtLeast(0)
            result.complete(RecordedClip(output.path, mime, duration, device.waveform().toByteArray().map { it.toInt().coerceIn(0, 127) }))
        } catch (error: Throwable) {
            if (error !is CancellationException) { status.value = status.value.copy(error = error.message ?: "Recording failed"); changed(true) }
            started.completeExceptionally(error); result.completeExceptionally(error)
            if (error is CancellationException) throw error
        } finally {
            withContext(NonCancellable) {
                try { device.close().await() }
                catch (error: Throwable) { cleanupFailure = combineFailure(cleanupFailure, error) }
                try { file?.closeAndJoin() }
                catch (error: Throwable) { cleanupFailure = combineFailure(cleanupFailure, error) }
                finally { frames.value = null; released(this@BrowserRecording); changed(true) }
            }
        }
    }
    override val open: Boolean get() = job.isActive
    override fun pause(paused: Boolean) {
        check(job.isActive && !finishing) { "Recording is not active" }
        this.paused = paused
        if (started.isCompleted) device.pause(paused)
    }
    override suspend fun finish(): RecordedClip {
        var failure: Throwable? = null
        try {
            started.await()
            check(job.isActive && !finishing) { "Recording is not active" }
            finishing = true; device.finish()
            return result.await()
        } catch (error: Throwable) { failure = error; throw error }
        finally {
            try { closeAndJoin() } catch (closing: Throwable) {
                val first = failure
                if (first == null) throw closing else if (first !== closing) first.addSuppressed(closing)
            }
        }
    }
    override fun cancel() {
        try { device.close() } catch (error: Throwable) { cleanupFailure = combineFailure(cleanupFailure, error) }
        finally { frames.value = null; job.cancel() }
    }
    override suspend fun closeAndJoin() { withContext(NonCancellable + ownerContext) {
        this@BrowserRecording.cancel(); job.join(); cleanupFailure?.let { throw it }
    } }
}
