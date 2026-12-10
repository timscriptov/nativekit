package com.mcal.media

import com.mcal.audio.PcmFormat
import com.mcal.io.RandomAccessSource
import com.mcal.runtime.AsyncCloseable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.atomicfu.atomic

public enum class MediaFailure { InvalidInput, Unsupported, Io, Decode, Limit, Cancelled, Closed, Busy, FormatChanged, Internal }
public class MediaException(public val kind: MediaFailure, message: String, cause: Throwable? = null) : Exception(message, cause)
internal fun mediaClosed(): MediaException = MediaException(MediaFailure.Closed, "Media resource is closed")

public data class MediaRuntimeOptions(
    public val maximumDecoders: Int = 8,
    /** Conservative reservations for SDK PCM/IO storage; excludes caller arrays and codec internals. */
    public val maximumBufferBytes: Int = 128 * 1024 * 1024,
    public val maximumPlayers: Int = 8,
) {
    init { require(maximumDecoders in 1..64 && maximumPlayers in 1..64 && maximumBufferBytes in 65536..512 * 1024 * 1024) }
}
public data class MediaDecodeOptions(
    public val trackId: UInt? = null,
    public val maximumSourceBytes: Long = 16L * 1024 * 1024 * 1024,
    public val maximumIoBytesPerOperation: Long = 64L * 1024 * 1024,
    public val maximumPacketsPerOperation: Int = 4096,
    public val maximumPacketBytes: Int = 4 * 1024 * 1024,
    public val maximumPacketFrames: Int = 65536,
    public val maximumChannels: Int = 8,
    public val maximumSampleRate: Int = 384000,
) {
    init {
        require(maximumSourceBytes >= 0 && maximumIoBytesPerOperation > 0 && maximumPacketsPerOperation in 1..65536)
        require(maximumPacketBytes in 1..16 * 1024 * 1024 && maximumPacketFrames in 1..65536 && maximumChannels in 1..8 && maximumSampleRate in 8000..384000)
    }
    internal val reservedBytes: Int get() = maximumPacketFrames * maximumChannels * 12 + 131072
}
public data class MediaAudioInfo(
    public val trackId: UInt,
    public val format: PcmFormat,
    public val container: String,
    public val codec: String,
    /** Canonical engine layout descriptor. Multichannel conversion still needs an explicit matrix. */
    public val channelLayout: String,
    public val totalFrames: Long?,
    public val durationNanos: Long?,
    public val firstFrame: Long,
    /** One is sample-precise. Coarser container timestamps carry this uncertainty in source frames. */
    public val positionAccuracyFrames: Long,
)
public data class MediaAudioRead(public val frames: Int, public val firstFrame: Long, public val timestampNanos: Long, public val end: Boolean)
public sealed interface MediaDecoderState {
    public data object Ready : MediaDecoderState
    public data object EndOfStream : MediaDecoderState
    public data object Closed : MediaDecoderState
    public data class Failed(public val error: MediaException) : MediaDecoderState
}

internal interface MediaFactory : AsyncCloseable {
    val bufferBytes: Int
    suspend fun openAudio(source: RandomAccessSource, options: MediaDecodeOptions): MediaDecoderDriver
    suspend fun openVideo(source: RandomAccessSource, options: MediaVideoDecodeOptions): MediaVideoDecoderDriver =
        throw MediaException(MediaFailure.Unsupported, "Video decoder is unavailable on this host")
}
internal interface MediaDecoderDriver : AsyncCloseable {
    val info: MediaAudioInfo
    fun stop()
    suspend fun read(destination: FloatArray, offsetFrames: Int, frames: Int): MediaAudioRead
    suspend fun seek(frame: Long): Long
}
internal expect suspend fun platformMediaFactory(): MediaFactory
internal suspend fun mediaSourceSize(source: RandomAccessSource): Long = try { source.size() } catch (error: Throwable) { throw mediaSourceError(error) }

/** Inherits a MediaOwner from the coroutine context when present. Without one, the caller owns close. */
public suspend fun openMediaRuntime(options: MediaRuntimeOptions = MediaRuntimeOptions(), owner: MediaOwner? = null): MediaRuntime =
    (owner ?: currentCoroutineContext()[MediaOwner] ?: currentCoroutineContext()[MediaCall]?.runtime?.owner)?.open(options)
        ?: openPlatformMediaRuntime(options)

internal suspend fun openPlatformMediaRuntime(options: MediaRuntimeOptions, owner: MediaOwner? = null,
    parent: kotlinx.coroutines.Job? = null): MediaRuntime {
    val acquired = atomic<MediaFactory?>(null)
    try {
        val factory = platformMediaFactory().also { acquired.value = it }
        currentCoroutineContext().ensureActive()
        if (factory.bufferBytes > options.maximumBufferBytes) throw MediaException(MediaFailure.Limit, "Media runtime storage budget is too small")
        return MediaRuntime(factory, options, parent = parent, owner = owner).also { acquired.value = null }
    } catch (error: Throwable) {
        withContext(NonCancellable) {
            try { acquired.getAndSet(null)?.closeAndJoin() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
        }
        throw error
    }
}
