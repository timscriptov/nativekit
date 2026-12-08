package com.mcal.audio

import kotlin.math.*

public enum class PcmBiquadType { LowPass, HighPass, BandPass, Notch, AllPass, Peaking, LowShelf, HighShelf }
public data class PcmBiquadSettings(
    public val type: PcmBiquadType,
    public val frequencyHz: Double,
    /** Q for pass, notch, all-pass and peaking filters. */
    public val q: Double = 0.7071067811865476,
    public val gainDb: Double = 0.0,
    /** Shelf slope; 1 gives the steepest monotonic shelf. */
    public val shelfSlope: Double = 1.0,
)

/** RBJ biquad equations: https://www.w3.org/TR/audio-eq-cookbook/.
 * Double state, independent channels and coefficient ramps; caller serializes access.
 */
public class PcmBiquad(format: PcmFormat, settings: PcmBiquadSettings) : PcmEffect(format) {
    private val coefficients = DoubleArray(5)
    private val target = DoubleArray(5)
    private val steps = DoubleArray(5)
    private val first = DoubleArray(format.channels)
    private val second = DoubleArray(format.channels)
    private var remaining = 0
    public var settings: PcmBiquadSettings = settings
        private set
    override val bufferBytes: Long get() = (15L + format.channels * 2L) * 8
    override val hasTail: Boolean get() = first.any { it != 0.0 } || second.any { it != 0.0 }
    init { configure(settings) }

    public fun configure(settings: PcmBiquadSettings, rampFrames: Int = 0) {
        require(rampFrames >= 0)
        val next = biquadCoefficients(format.sampleRate, settings)
        this.settings = settings
        for (index in 0..4) {
            target[index] = next[index]
            if (rampFrames == 0) { coefficients[index] = next[index]; steps[index] = 0.0 }
            else steps[index] = (next[index] - coefficients[index]) / rampFrames
        }
        remaining = rampFrames
    }

    override fun processBlock(samples: FloatArray, offsetFrames: Int, frames: Int) {
        var index = offsetFrames * format.channels
        repeat(frames) {
            if (remaining > 0) {
                for (coefficient in 0..4) coefficients[coefficient] += steps[coefficient]
                if (--remaining == 0) target.copyInto(coefficients)
            }
            val b0 = coefficients[0]; val b1 = coefficients[1]; val b2 = coefficients[2]
            val a1 = coefficients[3]; val a2 = coefficients[4]
            repeat(format.channels) { channel ->
                val input = samples[index].toDouble()
                val output = b0 * input + first[channel]
                first[channel] = pcmState(b1 * input - a1 * output + second[channel])
                second[channel] = pcmState(b2 * input - a2 * output)
                samples[index++] = pcmFloat(output)
            }
        }
    }
    override fun reset() { first.fill(0.0); second.fill(0.0); target.copyInto(coefficients); remaining = 0 }
}

internal fun biquadCoefficients(rate: Int, settings: PcmBiquadSettings): DoubleArray {
    require(settings.frequencyHz.isFinite() && settings.frequencyHz > 0.0 && settings.frequencyHz < rate * 0.5)
    require(settings.q.isFinite() && settings.q in 0.01..100.0)
    require(settings.gainDb.isFinite() && settings.gainDb in -60.0..60.0)
    require(settings.shelfSlope.isFinite() && settings.shelfSlope in 0.01..1.0)
    val angle = 2 * PI * settings.frequencyHz / rate
    val cosine = cos(angle); val sine = sin(angle)
    val amplitude = 10.0.pow(settings.gainDb / 40.0)
    val shelf = settings.type == PcmBiquadType.LowShelf || settings.type == PcmBiquadType.HighShelf
    val alpha = if (shelf) sine * .5 * sqrt((amplitude + 1 / amplitude) * (1 / settings.shelfSlope - 1) + 2)
        else sine / (2 * settings.q)
    val beta = 2 * sqrt(amplitude) * alpha
    val b0: Double; val b1: Double; val b2: Double
    val a0: Double; val a1: Double; val a2: Double
    when (settings.type) {
        PcmBiquadType.LowPass -> {
            b0 = (1 - cosine) * .5; b1 = 1 - cosine; b2 = b0
            a0 = 1 + alpha; a1 = -2 * cosine; a2 = 1 - alpha
        }
        PcmBiquadType.HighPass -> {
            b0 = (1 + cosine) * .5; b1 = -(1 + cosine); b2 = b0
            a0 = 1 + alpha; a1 = -2 * cosine; a2 = 1 - alpha
        }
        PcmBiquadType.BandPass -> {
            b0 = alpha; b1 = 0.0; b2 = -alpha
            a0 = 1 + alpha; a1 = -2 * cosine; a2 = 1 - alpha
        }
        PcmBiquadType.Notch -> {
            b0 = 1.0; b1 = -2 * cosine; b2 = 1.0
            a0 = 1 + alpha; a1 = -2 * cosine; a2 = 1 - alpha
        }
        PcmBiquadType.AllPass -> {
            b0 = 1 - alpha; b1 = -2 * cosine; b2 = 1 + alpha
            a0 = 1 + alpha; a1 = -2 * cosine; a2 = 1 - alpha
        }
        PcmBiquadType.Peaking -> {
            b0 = 1 + alpha * amplitude; b1 = -2 * cosine; b2 = 1 - alpha * amplitude
            a0 = 1 + alpha / amplitude; a1 = -2 * cosine; a2 = 1 - alpha / amplitude
        }
        PcmBiquadType.LowShelf -> {
            b0 = amplitude * ((amplitude + 1) - (amplitude - 1) * cosine + beta)
            b1 = 2 * amplitude * ((amplitude - 1) - (amplitude + 1) * cosine)
            b2 = amplitude * ((amplitude + 1) - (amplitude - 1) * cosine - beta)
            a0 = (amplitude + 1) + (amplitude - 1) * cosine + beta
            a1 = -2 * ((amplitude - 1) + (amplitude + 1) * cosine)
            a2 = (amplitude + 1) + (amplitude - 1) * cosine - beta
        }
        PcmBiquadType.HighShelf -> {
            b0 = amplitude * ((amplitude + 1) + (amplitude - 1) * cosine + beta)
            b1 = -2 * amplitude * ((amplitude - 1) + (amplitude + 1) * cosine)
            b2 = amplitude * ((amplitude + 1) + (amplitude - 1) * cosine - beta)
            a0 = (amplitude + 1) - (amplitude - 1) * cosine + beta
            a1 = 2 * ((amplitude - 1) - (amplitude + 1) * cosine)
            a2 = (amplitude + 1) - (amplitude - 1) * cosine - beta
        }
    }
    val result = doubleArrayOf(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
    require(result.all { it.isFinite() })
    // Jury stability conditions; avoid numerically degenerate cutoff/Q combinations.
    require(abs(result[4]) < 1.0 && abs(result[3]) < 1.0 + result[4]) { "Filter poles must be inside the unit circle" }
    return result
}
