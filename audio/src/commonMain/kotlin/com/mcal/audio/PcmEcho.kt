package com.mcal.audio

import kotlin.math.*

/** Feedback echo with a fixed delay. Changing mix preserves history; reset clears it. */
public class PcmEcho(
    format: PcmFormat,
    public val delayFrames: Int,
    feedback: Double = 0.0,
    dryGain: Double = 1.0,
    wetGain: Double = 0.5,
    maximumBufferBytes: Int = 16 * 1024 * 1024,
) : PcmEffect(format) {
    private val memory: FloatArray
    private var cursor = 0
    private var nonzero = 0
    private var feedback = 0.0
    private var dry = 1.0
    private var wet = 0.0
    override val bufferBytes: Long get() = memory.size * 4L
    override val hasTail: Boolean get() = nonzero > 0 && wet != 0.0
    init {
        require(delayFrames > 0 && delayFrames.toLong() <= format.sampleRate * 5L)
        require(maximumBufferBytes >= 0)
        val bytes = delayFrames.toLong() * format.channels * 4
        if (bytes > maximumBufferBytes) throw AudioException(AudioFailure.Limit, "Echo exceeds its sample storage budget")
        setMix(feedback, dryGain, wetGain)
        memory = FloatArray((bytes / 4).toInt())
    }
    public fun setMix(feedback: Double, dryGain: Double, wetGain: Double) {
        require(feedback.isFinite() && abs(feedback) < 1.0)
        require(dryGain.isFinite() && abs(dryGain) <= 8.0 && wetGain.isFinite() && abs(wetGain) <= 8.0)
        this.feedback = feedback; dry = dryGain; wet = wetGain
    }
    override fun processBlock(samples: FloatArray, offsetFrames: Int, frames: Int) {
        var index = offsetFrames * format.channels
        repeat(frames) {
            repeat(format.channels) {
                val input = samples[index].toDouble()
                val previous = memory[cursor]
                val stored = pcmFloat(pcmState(input + previous * feedback))
                if (previous != 0f) nonzero--
                if (stored != 0f) nonzero++
                memory[cursor] = stored
                samples[index++] = pcmFloat(input * dry + previous * wet)
                if (++cursor == memory.size) cursor = 0
            }
        }
    }
    override fun reset() { memory.fill(0f); cursor = 0; nonzero = 0 }
}

/** Linked-channel peak limiter: instantaneous attack, exponential release, no lookahead. */
public class PcmPeakLimiter(
    format: PcmFormat,
    threshold: Float = .98f,
    releaseMillis: Double = 50.0,
) : PcmEffect(format) {
    private var threshold = 1.0
    private var release = 0.0
    private var gain = 1.0
    public val reductionDb: Double get() = if (gain >= 1.0) 0.0 else -20 * log10(gain)
    init { configure(threshold, releaseMillis) }
    public fun configure(threshold: Float, releaseMillis: Double) {
        require(threshold.isFinite() && threshold > 0f && threshold <= 1f)
        require(releaseMillis.isFinite() && releaseMillis in .1..10000.0)
        this.threshold = threshold.toDouble()
        release = exp(-1000 / (format.sampleRate * releaseMillis))
    }
    override fun processBlock(samples: FloatArray, offsetFrames: Int, frames: Int) {
        var index = offsetFrames * format.channels
        repeat(frames) {
            var peak = 0.0
            repeat(format.channels) { peak = max(peak, abs(samples[index + it].toDouble())) }
            val desired = if (peak > threshold) threshold / peak else 1.0
            gain = if (desired < gain) desired else desired + (gain - desired) * release
            repeat(format.channels) {
                samples[index] = (samples[index].toDouble() * gain).coerceIn(-threshold, threshold).toFloat()
                index++
            }
        }
    }
    override fun reset() { gain = 1.0 }
}
