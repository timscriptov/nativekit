package com.mcal.audio

import kotlin.math.abs

/** Immutable descriptions. Mixers create and exclusively own the corresponding processor state.
 * Source effects use the mixer's negotiated output format, after sample-rate/channel conversion.
 */
public sealed interface PcmEffectSpec {
    public data class Gain(public val gainDb: Double) : PcmEffectSpec {
        init { gainFromDb(gainDb) }
    }
    public data class StereoBalance(public val balance: Double) : PcmEffectSpec {
        init { require(balance.isFinite() && balance in -1.0..1.0) }
    }
    public data class Biquad(public val settings: PcmBiquadSettings) : PcmEffectSpec
    public data class Echo(
        public val delayFrames: Int,
        public val feedback: Double = 0.0,
        public val dryGain: Double = 1.0,
        public val wetGain: Double = .5,
    ) : PcmEffectSpec {
        init {
            require(delayFrames > 0)
            require(feedback.isFinite() && abs(feedback) < 1)
            require(dryGain.isFinite() && abs(dryGain) <= 8 && wetGain.isFinite() && abs(wetGain) <= 8)
        }
    }
    public data class Limiter(public val threshold: Float = .98f, public val releaseMillis: Double = 50.0) : PcmEffectSpec {
        init {
            require(threshold.isFinite() && threshold > 0 && threshold <= 1)
            require(releaseMillis.isFinite() && releaseMillis in .1..10000.0)
        }
    }
}

/** Validate and account for every processor before allocating its sample/state arrays. */
internal class PcmEffectPlan(val format: PcmFormat, descriptions: List<PcmEffectSpec>) {
    private val specifications: List<PcmEffectSpec> = buildList {
        require(descriptions.size <= 32) { "An effect chain supports at most 32 stages" }
        for (spec in descriptions) { require(size < 32); add(spec) }
    }
    val isEmpty: Boolean get() = specifications.isEmpty()
    val bufferBytes: Long
    init {
        require(this.specifications.size <= 32) { "An effect chain supports at most 32 stages" }
        var bytes = 0L
        for (spec in this.specifications) {
            bytes += when (spec) {
                is PcmEffectSpec.Gain, is PcmEffectSpec.Limiter -> 0L
                is PcmEffectSpec.StereoBalance -> {
                    if (format.channels != 2) throw AudioException(AudioFailure.Unsupported, "Stereo balance requires stereo output")
                    0L
                }
                is PcmEffectSpec.Biquad -> { biquadCoefficients(format.sampleRate, spec.settings); (15L + format.channels * 2L) * 8 }
                is PcmEffectSpec.Echo -> {
                    require(spec.delayFrames.toLong() <= format.sampleRate * 5L) { "Echo delay must not exceed five seconds" }
                    spec.delayFrames.toLong() * format.channels * 4
                }
            }
        }
        bufferBytes = bytes
    }
    fun create(): PcmEffectChain = PcmEffectChain(format, specifications.map { spec ->
        when (spec) {
            is PcmEffectSpec.Gain -> PcmGain(format, spec.gainDb)
            is PcmEffectSpec.StereoBalance -> PcmStereoBalance(format, spec.balance)
            is PcmEffectSpec.Biquad -> PcmBiquad(format, spec.settings)
            is PcmEffectSpec.Echo -> PcmEcho(format, spec.delayFrames, spec.feedback, spec.dryGain, spec.wetGain, maximumBufferBytes = bufferBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            is PcmEffectSpec.Limiter -> PcmPeakLimiter(format, spec.threshold, spec.releaseMillis)
        }
    })
}

/** All calls are serialized by the owning mixer. Only extra silent input is subject to the tail cap. */
internal class MixerEffects(plan: PcmEffectPlan, maximumTailMillis: Int) {
    init { require(maximumTailMillis in 0..60000) }
    private val empty = plan.isEmpty
    private val chain = plan.create()
    private val channels = plan.format.channels
    private val limit = (plan.format.sampleRate.toLong() * maximumTailMillis / 1000).toInt()
    private val fade = minOf(limit, plan.format.sampleRate / 200) // Five milliseconds at the cap.
    private var age = 0
    var appendedFrames: Long = 0
        private set
    var truncated: Boolean = false
        private set
    val hasTail: Boolean get() = chain.hasTail

    fun processInput(samples: FloatArray, inputFrames: Int) {
        if (empty) return
        chain.process(samples, frames = inputFrames)
        if (inputFrames > 0) age = 0
    }
    fun appendTail(samples: FloatArray, inputFrames: Int, capacityFrames: Int): Int {
        if (empty) return inputFrames
        var frames = inputFrames
        // Inspect history per frame: EOF duration must not depend on processing block size.
        while (frames < capacityFrames && chain.hasTail && age < limit) {
            samples.fill(0f, frames * channels, (frames + 1) * channels)
            chain.process(samples, offsetFrames = frames, frames = 1)
            val remaining = limit - age
            if (remaining <= fade) {
                val gain = (remaining - 1).toDouble() / fade
                for (channel in 0 until channels) {
                    val index = frames * channels + channel
                    samples[index] = pcmFloat(samples[index].toDouble() * gain)
                }
            }
            if (appendedFrames == Long.MAX_VALUE) throw AudioException(AudioFailure.Limit, "Effect timeline is too long")
            frames++; age++; appendedFrames++
        }
        if (chain.hasTail && age == limit && (limit > 0 || inputFrames < capacityFrames)) { truncated = true; chain.reset() }
        return frames
    }
}
