package com.mcal.media

/** The owner serializes this fixed-size mapping. It records accepted PCM, not queued requests.
 * One retained anchor preserves the last consumed frame across timestamp discontinuities.
 */
internal class MediaPlayerTimeline(capacity: Int, first: Long) {
    private val starts = LongArray(capacity)
    private val positions = LongArray(capacity)
    private val lengths = LongArray(capacity)
    private var head = 0
    private var count = 0
    private var anchor = first
    private var observed = 0L
    var accepted = 0L
        private set
    private fun tail(): Int = (head + count - 1) % starts.size
    private fun merge(first: Long): Boolean = count > 0 && positions[tail()] + lengths[tail()] == first
    fun hasCapacity(first: Long): Boolean = count < starts.size || merge(first)
    fun record(first: Long, frames: Int) {
        check(frames > 0 && first >= 0 && frames.toLong() <= Long.MAX_VALUE-first && frames.toLong() <= Long.MAX_VALUE-accepted)
        if (merge(first)) lengths[tail()] += frames
        else {
            check(count < starts.size)
            val index = (head + count) % starts.size; starts[index] = accepted; positions[index] = first; lengths[index] = frames.toLong(); count++
        }
        accepted += frames
    }
    fun observe(processed: Long): Long {
        observed = maxOf(observed, minOf(processed, accepted))
        while (count > 0 && starts[head] + lengths[head] <= observed) {
            anchor = positions[head] + lengths[head]; head = (head + 1) % starts.size; count--
        }
        if (count == 0) return anchor
        val consumed = observed - starts[head]
        return if (consumed > 0) positions[head] + consumed else anchor
    }
}
internal fun mediaFrameNanos(frame: Long, rate: Int): Long {
    val whole = frame / rate; val fraction = frame % rate * 1_000_000_000 / rate
    return if (whole > (Long.MAX_VALUE-fraction) / 1_000_000_000) Long.MAX_VALUE else whole*1_000_000_000+fraction
}
