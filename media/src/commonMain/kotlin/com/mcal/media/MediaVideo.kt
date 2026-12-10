package com.mcal.media

import com.mcal.runtime.AsyncCloseable

/** A preference, not a guarantee that the host exposes or uses a hardware decoder. */
public enum class MediaHardwarePreference { Automatic, PreferHardware, PreferSoftware }
public data class MediaVideoDecodeOptions(
    public val trackId: UInt? = null,
    public val maximumSourceBytes: Long = 16L * 1024 * 1024 * 1024,
    public val maximumIoBytesPerOperation: Long = 64L * 1024 * 1024,
    public val maximumPacketsPerOperation: Int = 4096,
    public val maximumPacketBytes: Int = 4 * 1024 * 1024,
    public val maximumWidth: Int = 1920,
    public val maximumHeight: Int = 1080,
    public val maximumBufferedFrames: Int = 4,
    public val hardwarePreference: MediaHardwarePreference = MediaHardwarePreference.Automatic,
) {
    init {
        require(maximumSourceBytes >= 0 && maximumIoBytesPerOperation > 0 && maximumPacketsPerOperation in 1..65536)
        require(maximumPacketBytes in 1..16 * 1024 * 1024 && maximumWidth in 1..16384 && maximumHeight in 1..16384)
        require(maximumWidth.toLong() * maximumHeight <= 64L * 1024 * 1024 && maximumBufferedFrames in 1..16)
    }
    /** Bounds SDK encoded/decoded storage; caller output and opaque codec internals are excluded. */
    internal val reservedBytes: Long get() = maximumWidth.toLong() * maximumHeight * 4 * (maximumBufferedFrames + 2) + maximumPacketBytes.toLong() * 3 + 131072
}
public data class MediaVideoInfo(
    public val trackId: UInt,
    public val width: Int,
    public val height: Int,
    public val container: String,
    public val codec: String,
    public val durationNanos: Long?,
    public val firstTimestampNanos: Long,
    public val positionAccuracyNanos: Long,
    public val backend: String,
    /** Null when the host does not reveal whether hardware is used. */
    public val hardwareAccelerated: Boolean? = null,
) {
    init {
        require(width in 1..16384 && height in 1..16384 && width.toLong()*height<=64L*1024*1024)
        require(positionAccuracyNanos>0 && (durationNanos==null || durationNanos>=0))
    }
    /** Tightly packed, unpremultiplied RGBA8 in sRGB, one complete frame per read. */
    public val frameBytes: Int get() = width * height * 4
}
/** Time and duration describe a frame only when bytes is nonzero. */
public data class MediaVideoRead(public val bytes: Int, public val timestampNanos: Long, public val durationNanos: Long, public val end: Boolean)
internal interface MediaVideoDecoderDriver : AsyncCloseable {
    val info: MediaVideoInfo
    fun stop()
    suspend fun read(destination: ByteArray, offsetBytes: Int): MediaVideoRead
    suspend fun seek(timestampNanos: Long): Long
}
