@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, com.mcal.io.NativeStorageHostApi::class)
package com.mcal.capture.desktop

import com.mcal.capture.*
import com.mcal.capture.engine.NativeCaptureEngine
import com.mcal.io.nativeFilePath
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

@RequiresOptIn("NativeKit's desktop window installs this SDK device owner")
public annotation class DesktopCaptureHostApi

/** Real system devices and packaged GStreamer codecs, owned by one SDK window UI dispatcher. */
@DesktopCaptureHostApi
public class DesktopCaptureFactory private constructor(
    private val engine: NativeCaptureEngine,
    override val captureCapabilities: CaptureCapabilities,
    private val owner: CoroutineScope,
    private val changed: (Boolean) -> Unit,
) : CaptureFactory {
    public companion object {
        /** Call on the window UI owner. Device/encoder probes run on a worker dispatcher. */
        public suspend fun create(owner: CoroutineScope, changed: (layout: Boolean) -> Unit = {}, runtimePath: String? = null): DesktopCaptureFactory {
            requireNotNull(owner.coroutineContext[Job]) { "Capture needs an owning Job" }
            currentCoroutineContext().ensureActive()
            val result = withContext(Dispatchers.Default) {
                val engine = DesktopCaptureEngine.instance(runtimePath)
                engine to engine.capabilities()
            }
            currentCoroutineContext().ensureActive()
            check(owner.isActive) { "Capture window is closed" }
            return DesktopCaptureFactory(result.first, result.second, owner, changed)
        }
    }
    private val thread = desktopCaptureThreadId()
    private val ownerContext = owner.coroutineContext.minusKey(Job)
    private val resources = LinkedHashSet<DesktopCapture>()
    private var active = false
    private var closed = false
    private var next = 0L
    private fun thread() { check(desktopCaptureThreadId() == thread) { "Capture belongs to its desktop UI owner" } }
    private fun alive() {
        thread(); check(!closed && owner.isActive) { "Capture window is closed" }
        if (!active) throw CaptureException(CaptureErrorCode.Inactive, "Capture window is not visible")
    }
    override suspend fun prepareCapture(camera: Boolean, audio: Boolean, rearCamera: Boolean) {
        alive()
        if (camera && !captureCapabilities.photo || audio && !captureCapabilities.audio)
            throw CaptureException(CaptureErrorCode.Unsupported, "Capture device or required recording encoder is unavailable")
        // OS/device permission failures are surfaced by the real source graph when opening.
        currentCoroutineContext().ensureActive()
    }
    override fun recordingExtension(kind: CaptureKind): String = if (kind == CaptureKind.VOICE) "m4a" else "mp4"
    override fun camera(rear: Boolean): CameraPreview { alive(); if (!captureCapabilities.photo) unsupported(); return create(0u,null,null,rear) }
    override fun record(output: CaptureOutput, request: CaptureRequest): CaptureRecording {
        alive(); if (!captureCapabilities.audio || request.kind != CaptureKind.VOICE && !captureCapabilities.video) unsupported()
        return create(if (request.kind == CaptureKind.VOICE) 1u else 2u,output.fileSystem.nativeFilePath(output.path),output.path,request.rearCamera)
    }
    override suspend fun jpeg(frame: VideoFrame): ByteArray = withContext(Dispatchers.Default) { engine.jpeg(frame) }
    private fun unsupported(): Nothing = throw CaptureException(CaptureErrorCode.Unsupported, "Required device/encoder combination is unavailable")
    private fun create(kind: UInt, path: String?, resultPath: String?, rear: Boolean): DesktopCapture {
        check(next < Long.MAX_VALUE)
        val resource = "nativekit:capture/desktop/${hashCode()}/${++next}"
        return DesktopCapture(engine,owner,kind,path,resultPath,rear,resource,changed) { resources.remove(it) }.also { resources.add(it) }
    }
    override fun frame(resource: String): VideoFrame? { thread(); return resources.firstNotNullOfOrNull { it.frame.value?.takeIf { value -> value.resource == resource } } }
    /** The root host uses this after async construction; application code does not supply adapters. */
    public fun setActive(value: Boolean) { thread(); if (closed) return; active = value; if (!value) resources.toList().forEach { it.cancel() } }
    public fun dispose() { if (closed) return; thread(); closed = true; active = false; resources.toList().forEach { it.cancel() } }
    public suspend fun closeAndJoin() { withContext(NonCancellable + ownerContext) { dispose(); resources.toList().forEach { it.closeAndJoin() } } }
    /** Diagnostic snapshot of exact device caps and actually probed codec/muxer combinations. */
    public suspend fun probeManifest(): String = withContext(Dispatchers.Default) { engine.probeManifest() }
}

private class DesktopCapture(
    private val engine: NativeCaptureEngine,owner: CoroutineScope,private val kind: UInt,
    path: String?,private val resultPath: String?,rear: Boolean,private val resource: String,
    private val changed: (Boolean) -> Unit,private val released: (DesktopCapture) -> Unit,
) : CameraPreview,CaptureRecording {
    private val thread = desktopCaptureThreadId()
    private val ownerContext = owner.coroutineContext.minusKey(Job)
    private val mutableFrame = MutableStateFlow<VideoFrame?>(null)
    override val frame: StateFlow<VideoFrame?> = mutableFrame.asStateFlow()
    private val mutableError = MutableStateFlow<String?>(null)
    override val error: StateFlow<String?> = mutableError.asStateFlow()
    private val mutableProgress = MutableStateFlow(ClipProgress())
    override val progress: StateFlow<ClipProgress> = mutableProgress.asStateFlow()
    private val handle = engine.open(kind,path,rear,0)
    private var cancelled = false
    private val job = owner.launch(start = CoroutineStart.ATOMIC) {
        try {
            while (true) {
                ensureActive()
                val next = engine.progress(handle); val previous = mutableProgress.value; mutableProgress.value = next
                if (next.error != null) { mutableError.value = next.error; changed(true) }
                else if (next != previous) changed(true)
                if (kind != 1u && next.error == null && !next.finished) {
                    val old = mutableFrame.value
                    engine.frame(handle,old?.serial ?: 0,resource)?.let { frame ->
                        mutableFrame.value = frame; changed(old == null || old.width != frame.width || old.height != frame.height)
                    }
                }
                delay(33)
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (failure: Throwable) {
            mutableError.value = failure.message ?: "Capture failed"
            mutableProgress.value = mutableProgress.value.copy(error = mutableError.value); changed(true)
            awaitCancellation()
        } finally {
            withContext(NonCancellable) {
                try { withContext(Dispatchers.Default) { engine.close(handle) } }
                finally { mutableFrame.value = null; released(this@DesktopCapture); changed(true) }
            }
        }
    }
    fun cancel() {
        if (cancelled) return
        check(desktopCaptureThreadId() == thread)
        cancelled = true; engine.cancel(handle); mutableFrame.value = null; job.cancel()
    }
    override suspend fun closeAndJoin() { withContext(NonCancellable + ownerContext) { cancel(); job.join() } }
    override fun pause(paused: Boolean) { check(!cancelled && desktopCaptureThreadId() == thread); engine.pause(handle,paused) }
    override suspend fun finish(): RecordedClip {
        check(!cancelled && kind != 0u)
        try { return withContext(Dispatchers.Default) {
            engine.finish(handle,checkNotNull(resultPath),if (kind == 1u) "audio/mp4" else "video/mp4")
        } } finally { closeAndJoin() }
    }
}
