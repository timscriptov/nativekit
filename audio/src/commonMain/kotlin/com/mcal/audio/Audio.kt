package com.mcal.audio

import com.mcal.runtime.AsyncCloseable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.SharedFlow

public enum class AudioFailure { InvalidInput, Unsupported, PermissionDenied, NoDevice, DeviceBusy, DeviceLost, Interrupted, Closed, Limit, Backend, Internal }
public class AudioException(public val kind: AudioFailure, message: String, cause: Throwable? = null) : Exception(message, cause)
internal fun closed(): AudioException = AudioException(AudioFailure.Closed, "Audio resource is closed")

public data class AudioRuntimeOptions(
    public val maximumStreams: Int = 8,
    /** SDK-owned PCM storage, excluding OS buffers, application arrays and managed-object overhead. */
    public val maximumBufferBytes: Int = 16 * 1024 * 1024,
    public val maximumDevices: Int = 64,
) {
    init { require(maximumStreams in 1..64 && maximumBufferBytes in 65536..64 * 1024 * 1024 && maximumDevices in 1..256) }
}
public data class PcmFormat(public val sampleRate: Int, public val channels: Int) {
    init { require(sampleRate in 8000..384000 && channels in 1..8) }
}
public data class AudioStreamOptions(
    /** Null selects this host's default device. IDs are local to the host/permission scope. */
    public val deviceId: String? = null,
    public val sampleRate: Int? = null,
    public val channels: Int? = null,
    /** A hint; [AudioStream.format] and callbackFrames report the negotiated result. */
    public val bufferFrames: Int? = null,
    public val queueFrames: Int = 4800,
) {
    init {
        require(deviceId == null || deviceId.isNotBlank() && deviceId.length <= 4096)
        require(sampleRate == null || sampleRate in 8000..384000)
        require(channels == null || channels in 1..8)
        require(bufferFrames == null || bufferFrames in 16..65536)
        require(queueFrames in 128..65536)
    }
    internal val reservedBytes: Int get() = queueFrames * 96 + minOf(queueFrames, 512) * 128 + 1024
}
public data class AudioCapabilities(
    public val output: Boolean,
    public val input: Boolean,
    public val inputDeviceSelection: Boolean,
    public val outputDeviceSelection: Boolean,
    public val userActivationMayBeRequired: Boolean,
)
public data class AudioDevice(
    public val id: String, public val name: String,
    public val input: Boolean, public val output: Boolean,
    public val defaultInput: Boolean, public val defaultOutput: Boolean,
)
public data class AudioDeviceCatalog(public val generation: Long, public val host: String, public val devices: List<AudioDevice>, public val truncated: Boolean)
public sealed interface AudioStreamState {
    public data object Running : AudioStreamState
    /** Call AudioRuntime.activate() from a user action to resume a browser output. */
    public data object Suspended : AudioStreamState
    public data object Closed : AudioStreamState
    public data class Failed(public val error: AudioException) : AudioStreamState
}
public data class AudioStats(
    public val submittedFrames: Long, public val processedFrames: Long, public val deviceFrames: Long,
    public val lostFrames: Long, public val xruns: Long, public val latencyNanos: Long, public val clockNanos: Long,
)
public data class AudioRead(public val frames: Int, public val firstFrame: Long, public val timestampNanos: Long, public val skippedFrames: Long)

/** Owns all streams, including opening requests. Its closeAndJoin is terminal and idempotent. */
public interface AudioRuntime : AsyncCloseable {
    /** Latest meaningful catalog snapshot. Null until the first SDK enumeration completes.
     * SDK runtimes monitor changes automatically; custom runtimes may leave this empty.
     * The last snapshot remains readable after close; deviceEvents reports terminal close.
     */
    public val deviceCatalog: StateFlow<AudioDeviceCatalog?> get() = emptyAudioDeviceCatalog
    /** Bounded/coalesced device changes and monitoring failures; slow readers may skip changes. */
    public val deviceEvents: SharedFlow<AudioDeviceEvent> get() = emptyAudioDeviceEvents
    /** Session controls supplied by SDK runtimes; absent on custom runtimes without session ownership. */
    public val session: AudioSession? get() = null
    public val capabilities: AudioCapabilities
    public suspend fun devices(refresh: Boolean = false): AudioDeviceCatalog
    public suspend fun openOutput(options: AudioStreamOptions = AudioStreamOptions()): AudioOutput
    /** One owned device output with bounded, independently controlled PCM sources. */
    public suspend fun openMixer(options: AudioMixerOptions = AudioMixerOptions()): AudioMixer
    /** Requests microphone permission through the SDK/browser host where necessary. */
    public suspend fun openInput(options: AudioStreamOptions = AudioStreamOptions()): AudioInput
    /** Browser autoplay permission is tied to a user gesture. Native runtimes return true. */
    public suspend fun activate(): Boolean
    public fun nowNanos(): Long
    public companion object {
        /** A window.scope inherits its SDK audio owner. An explicit owner also works from a ViewModel scope. */
        public suspend fun open(options: AudioRuntimeOptions = AudioRuntimeOptions(), owner: AudioOwner? = null): AudioRuntime =
            (owner ?: currentCoroutineContext()[AudioOwner])?.open(options) ?: openPlatformAudio(options)
    }
}
public interface AudioStream : AsyncCloseable {
    public val format: PcmFormat
    public val deviceId: String
    public val queueFrames: Int
    public val callbackFrames: Int?
    public val state: StateFlow<AudioStreamState>
    public suspend fun stats(): AudioStats
}
public interface AudioOutput : AudioStream {
    /** Interleaved normalized Float32. Offset/count and return value are FRAMES, not samples.
     * Waits for capacity; a successful non-empty write accepts at least one complete frame.
     * Values outside [-1,1] are clipped; non-finite values reject the whole requested slice.
     * Cancellation may leave an already accepted prefix queued. The array is never retained.
     */
    public suspend fun write(samples: FloatArray, offsetFrames: Int = 0, frames: Int = samples.size / format.channels - offsetFrames): Int
    /** Waits for frames already submitted to reach the OS render callback, not the speakers. */
    public suspend fun drain()
}
public interface AudioInput : AudioStream {
    /** Reads complete contiguous frames. Overflow drops new frames and reports a position gap.
     * Timestamps use AudioRuntime.nowNanos's monotonic clock domain, not wall time.
     * Waits for input; closing throws AudioException(Closed) instead of an ambiguous EOF.
     */
    public suspend fun read(destination: FloatArray, offsetFrames: Int = 0, frames: Int = destination.size / format.channels - offsetFrames): AudioRead
}
public suspend fun AudioOutput.writeFully(samples: FloatArray, offsetFrames: Int = 0, frames: Int = samples.size / format.channels - offsetFrames) {
    requireFrames(samples, format.channels, offsetFrames, frames)
    var written = 0
    while (written < frames) written += write(samples, offsetFrames + written, frames - written)
}
internal fun requireFrames(samples: FloatArray, channels: Int, offset: Int, count: Int) {
    require(samples.size % channels == 0 && offset >= 0 && count >= 0 && offset <= samples.size / channels && count <= samples.size / channels - offset)
}
internal fun requireFinite(samples: FloatArray, channels: Int, offset: Int, frames: Int) {
    for (index in offset * channels until (offset + frames) * channels) require(samples[index].isFinite()) { "PCM samples must be finite" }
}
internal expect suspend fun openPlatformAudio(options: AudioRuntimeOptions): AudioRuntime
