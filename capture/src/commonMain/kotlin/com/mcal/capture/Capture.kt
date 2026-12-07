package com.mcal.capture

import com.mcal.lifecycle.LifecycleState
import com.mcal.runtime.AsyncCloseable
import com.mcal.io.FileSystem
import kotlinx.coroutines.flow.StateFlow

public class CaptureFailure(public val stage: String, public val platformCode: Int) :
    IllegalStateException("$stage ($platformCode)")

/** An owned RGBA frame, or a host image identified by resource. Treat pixels as read-only. */
public data class VideoFrame(
    public val width: Int,
    public val height: Int,
    public val rgba: ByteArray,
    public val serial: Long,
    public val resource: String? = null,
) {
    override fun toString(): String = "VideoFrame(${width}x$height, ${rgba.size} bytes, serial=$serial, resource=${resource?.take(128)})"
}

public data class ClipProgress(
    public val durationMs: Long = 0,
    public val positionMs: Long = 0,
    public val peak: Int = 0,
    public val finished: Boolean = false,
    public val error: String? = null,
)

public data class RecordedClip(
    public val path: String,
    public val mime: String,
    public val durationMs: Long,
    public val waveform: List<Int>,
)

/** A new file in application storage. Parent directories must exist; existing files are preserved. */
public data class CaptureOutput(public val fileSystem: FileSystem, public val path: String) {
    init { require(path.isNotBlank() && '\u0000' !in path) { "A recording output file is required" } }
}

/** Closing cancels capture and releases the device; finish finalizes the output container. */
public interface CaptureRecording : AsyncCloseable {
    public val progress: StateFlow<ClipProgress>
    public val frame: StateFlow<VideoFrame?>
    public suspend fun finish(): RecordedClip
    public fun pause(paused: Boolean)
}

public interface CameraPreview : AsyncCloseable {
    public val frame: StateFlow<VideoFrame?>
    public val error: StateFlow<String?>
}

public enum class CaptureKind { VOICE, VIDEO_NOTE, VIDEO }
public data class CaptureRequest(public val kind: CaptureKind, public val rearCamera: Boolean = false)
public data class CaptureCapabilities(
    public val photo: Boolean = false,
    public val audio: Boolean = false,
    public val video: Boolean = false,
    public val pause: Boolean = false,
    public val videoPause: Boolean = false,
    public val flip: Boolean = false,
)

/**
 * System device boundary. Implementations request OS permission in prepareCapture and must
 * release acquired resources if construction fails. Frames are conflated, never an unbounded queue.
 * Calls run on the dispatcher supplied to CaptureProvider.bindToLifecycle.
 */
public interface CaptureFactory {
    public val captureCapabilities: CaptureCapabilities
    public fun recordingExtension(kind: CaptureKind): String = if (kind == CaptureKind.VOICE) "ogg" else "webm"
    public suspend fun prepareCapture(camera: Boolean, audio: Boolean, rearCamera: Boolean = true) {}
    public fun camera(rear: Boolean = true): CameraPreview
    /** Encodes an owned preview frame; no input file is modified. */
    public suspend fun jpeg(frame: VideoFrame): ByteArray
    public fun record(output: CaptureOutput, request: CaptureRequest): CaptureRecording
    /** Resolves a live frame resource for the SDK renderer without an application image adapter. */
    public fun frame(resource: String): VideoFrame? = null
}

public enum class CaptureUseCase { Preview, ImageCapture, ImageAnalysis, VideoCapture, AudioCapture }
public enum class CapturePhase { Suspended, Opening, Ready, Recording, Paused, Failed, Closed }
public enum class CaptureErrorCode { Unsupported, Inactive, Device, Interrupted, PermissionDenied, PermissionBlocked, Configuration }
public data class CaptureError(
    public val code: CaptureErrorCode,
    public val message: String,
    public val platformCode: Int? = null,
)
public class CaptureException(public val code: CaptureErrorCode, message: String) : IllegalStateException(message)

public data class CaptureConfiguration(
    public val useCases: Set<CaptureUseCase>,
    public val rearCamera: Boolean = true,
    public val minimumActiveState: LifecycleState = LifecycleState.Started,
) {
    init {
        require(useCases.isNotEmpty()) { "At least one capture use case is required" }
        require(minimumActiveState == LifecycleState.Started || minimumActiveState == LifecycleState.Resumed)
    }
}

public data class CaptureState(
    public val phase: CapturePhase = CapturePhase.Suspended,
    public val rearCamera: Boolean = true,
    public val progress: ClipProgress = ClipProgress(),
    public val error: CaptureError? = null,
)
