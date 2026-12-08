package com.mcal.audio

/** Source position handed to the OS render callback, not a physical speaker timestamp.
 * Converted frames exclude inserted effect/gap frames. Deliberate effect delays are not
 * compensated. Device latency is the backend's estimate, excluding source buffering/effects.
 * Source frames/nanoseconds use the input rate; converted/output/pendingOutputFrames use
 * the mixer's rate. Source position uses an exact integer ratio and clamps at accepted input.
 */
public data class AudioPlaybackPosition(
    public val sourceFrames: Long,
    public val sourceNanos: Long,
    public val convertedFrames: Long,
    public val outputFrames: Long,
    public val pendingSourceFrames: Long,
    public val pendingOutputFrames: Long,
    public val deviceLatencyNanos: Long,
    public val clockNanos: Long,
    /** Ended source and its own effect tail reached the OS callback. Shared master tails are separate. */
    public val complete: Boolean,
)

internal data class MixerPosition(
    val source: AudioMixerChannel, val frames: Long, val converted: Long, val ended: Boolean,
    val blockFrames: Int, val blockConverted: Int,
)

internal fun playbackBytes(queueFrames: Int, blockFrames: Int): Long = (queueFrames + blockFrames + 1L) * 16

/** Two bitmaps per in-flight device frame, independent of source count and stream duration.
 * The owner serializes all calls. Slots are cleared from pending frames before reuse.
 */
internal class AudioPlaybackClock(queueFrames: Int, blockFrames: Int, maximumChannels: Int) {
    private val capacity = queueFrames + blockFrames + 1
    private var output: LongArray? = LongArray(capacity)
    private var converted: LongArray? = LongArray(capacity)
    private var sources: Array<AudioMixerChannel?>? = arrayOfNulls(maximumChannels)
    private var head = 0
    private var count = 0
    private var submitted = 0L
    private var processed = 0L
    private var knownProcessed = 0L
    var clockNanos: Long = 0
        private set
    val freeFrames: Int get() = capacity - count
    val pendingFrames: Int get() = count

    fun attach(source: AudioMixerChannel) {
        val sources = checkNotNull(sources)
        val slot = sources.indexOfFirst { it == null }
        check(slot >= 0)
        source.clockSlot = slot; sources[slot] = source
    }
    fun detach(source: AudioMixerChannel) {
        val sources = sources ?: return
        val slot = source.clockSlot
        if (slot < 0 || sources[slot] !== source) return
        source.clockSlot = -1; sources[slot] = null
        val mask = (1L shl slot).inv()
        val output = checkNotNull(output); val converted = checkNotNull(converted)
        var index = head
        repeat(count) {
            output[index] = output[index] and mask; converted[index] = converted[index] and mask
            if (++index == capacity) index = 0
        }
    }
    fun observe(stats: AudioStats) {
        knownProcessed = maxOf(knownProcessed, stats.processedFrames)
        clockNanos = maxOf(clockNanos, stats.clockNanos)
        retire()
    }
    fun record(frames: Int, positions: List<MixerPosition>, offset: Int) {
        require(frames in 1..freeFrames)
        if (frames.toLong() > Long.MAX_VALUE - submitted) throw AudioException(AudioFailure.Limit, "Playback timeline is too long")
        val output = checkNotNull(output); val converted = checkNotNull(converted); val sources = checkNotNull(sources)
        val start = (head + count) % capacity
        var index = start
        repeat(frames) {
            output[index] = 0; converted[index] = 0
            if (++index == capacity) index = 0
        }
        for (position in positions) {
            val slot = position.source.clockSlot
            if (slot < 0 || sources[slot] !== position.source) continue
            val bit = 1L shl slot
            val contributed = minOf(frames, maxOf(0, position.blockFrames - offset))
            val pcm = minOf(contributed, maxOf(0, position.blockConverted - offset))
            index = start
            repeat(contributed) { frame ->
                output[index] = output[index] or bit
                if (frame < pcm) converted[index] = converted[index] or bit
                if (++index == capacity) index = 0
            }
        }
        submitted += frames; count += frames
        retire() // A device can consume a prefix before its write returns to the owner.
    }
    private fun retire() {
        val target = minOf(knownProcessed, submitted)
        val sources = checkNotNull(sources); val output = checkNotNull(output); val converted = checkNotNull(converted)
        while (processed < target) {
            var mask = output[head]
            while (mask != 0L) {
                val slot = mask.countTrailingZeroBits()
                sources[slot]?.advancePlayback(converted[head] and (1L shl slot) != 0L)
                mask = mask and (mask - 1)
            }
            output[head] = 0; converted[head] = 0
            if (++head == capacity) head = 0
            processed++; count--
        }
    }
    fun clear() {
        sources?.forEach { it?.clockSlot = -1 }
        output = null; converted = null; sources = null; count = 0
    }
}

internal fun playbackSourceFrames(converted: Long, inputRate: Int, outputRate: Int, accepted: Long): Long {
    val whole = converted / outputRate
    val remainder = converted % outputRate * inputRate / outputRate
    if (remainder >= accepted || whole > (accepted - remainder) / inputRate) return accepted
    return whole * inputRate + remainder
}
internal fun audioFrameNanos(frames: Long, rate: Int): Long {
    val whole = frames / rate
    val remainder = frames % rate * 1_000_000_000 / rate
    return if (whole > (Long.MAX_VALUE - remainder) / 1_000_000_000) Long.MAX_VALUE else whole * 1_000_000_000 + remainder
}
