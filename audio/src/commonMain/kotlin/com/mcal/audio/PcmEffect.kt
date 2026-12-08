package com.mcal.audio

import kotlin.math.*

/** Stateful, interleaved Float32 processing. Process, configure and reset on one worker.
 * These processors do not run on the native device callback or retain the caller's array.
 */
public abstract class PcmEffect(public val format: PcmFormat) {
    /** Retained sample/state arrays; excludes managed-object overhead and caller buffers. */
    public open val bufferBytes: Long get() = 0
    /** Whether a subsequent silent block can still produce an effect tail. */
    public open val hasTail: Boolean get() = false

    public fun process(samples: FloatArray, offsetFrames: Int = 0, frames: Int = samples.size / format.channels - offsetFrames) {
        requireFrames(samples, format.channels, offsetFrames, frames)
        requireFinite(samples, format.channels, offsetFrames, frames)
        processBlock(samples, offsetFrames, frames)
        requireFinite(samples, format.channels, offsetFrames, frames)
    }

    protected abstract fun processBlock(samples: FloatArray, offsetFrames: Int, frames: Int)
    public abstract fun reset()
}

/** Saturate arithmetic overflow without clipping ordinary effect headroom to [-1, 1]. */
internal fun pcmFloat(value: Double): Float = value.coerceIn(-Float.MAX_VALUE.toDouble(), Float.MAX_VALUE.toDouble()).toFloat()
internal fun pcmState(value: Double): Double = if (abs(value) < 1e-20) 0.0 else value
internal fun gainFromDb(value: Double): Double {
    require(value.isFinite() && value in -160.0..60.0) { "Gain must be between -160 and 60 dB" }
    return 10.0.pow(value / 20.0)
}

public class PcmGain(format: PcmFormat, gainDb: Double = 0.0) : PcmEffect(format) {
    private var target = gainFromDb(gainDb)
    private var gain = target
    private var step = 0.0
    private var remaining = 0

    /** The last frame of a nonzero ramp reaches the target exactly. */
    public fun setGainDb(gainDb: Double, rampFrames: Int = 0) {
        val next = gainFromDb(gainDb)
        require(rampFrames >= 0)
        target = next; remaining = rampFrames
        if (rampFrames == 0) { gain = target; step = 0.0 }
        else step = (target - gain) / rampFrames
    }

    override fun processBlock(samples: FloatArray, offsetFrames: Int, frames: Int) {
        var index = offsetFrames * format.channels
        repeat(frames) {
            if (remaining > 0) {
                gain += step
                if (--remaining == 0) gain = target
            }
            repeat(format.channels) { samples[index] = pcmFloat(samples[index].toDouble() * gain); index++ }
        }
    }
    override fun reset() { gain = target; step = 0.0; remaining = 0 }
}

/** Stereo balance: center preserves both channels; endpoints mute the opposite side. */
public class PcmStereoBalance(format: PcmFormat, balance: Double = 0.0) : PcmEffect(format) {
    private var left = 1.0
    private var right = 1.0
    init { require(format.channels == 2); setBalance(balance) }
    public fun setBalance(balance: Double) {
        require(balance.isFinite() && balance in -1.0..1.0)
        left = if (balance > 0.0) 1.0 - balance else 1.0
        right = if (balance < 0.0) 1.0 + balance else 1.0
    }
    override fun processBlock(samples: FloatArray, offsetFrames: Int, frames: Int) {
        var index = offsetFrames * 2
        repeat(frames) {
            samples[index] = pcmFloat(samples[index].toDouble() * left)
            samples[index + 1] = pcmFloat(samples[index + 1].toDouble() * right)
            index += 2
        }
    }
    override fun reset() {}
}

public class PcmEffectChain(format: PcmFormat, effects: List<PcmEffect>) : PcmEffect(format) {
    private val stages: List<PcmEffect> = buildList {
        require(effects.size <= 32)
        for (effect in effects) {
            require(effect.format == format) { "Effect formats must match" }
            if (effect is PcmEffectChain) addAll(effect.stages) else add(effect)
            require(size <= 32) { "A chain supports at most 32 processor stages" }
        }
    }
    override val bufferBytes: Long
    override val hasTail: Boolean get() = stages.any { it.hasTail }
    init {
        var bytes = 0L
        for ((index, effect) in stages.withIndex()) {
            require(effect.format == format) { "Effect formats must match" }
            require((0 until index).none { stages[it] === effect }) { "Each stage needs its own processor state" }
            val amount = effect.bufferBytes
            require(amount >= 0 && amount <= Long.MAX_VALUE - bytes)
            bytes += amount
        }
        bufferBytes = bytes
    }
    override fun processBlock(samples: FloatArray, offsetFrames: Int, frames: Int) {
        for (stage in stages) stage.process(samples, offsetFrames, frames)
    }
    override fun reset() { stages.forEach { it.reset() } }
}

public data class PcmLevels(
    public val frames: Long,
    public val peak: List<Float>,
    public val rms: List<Float>,
    /** Frames containing at least one sample outside [-1, 1]. */
    public val clippedFrames: Long,
)

/** A transparent meter. Snapshots copy state and can optionally start a new measurement window. */
public class PcmLevelMeter(format: PcmFormat) : PcmEffect(format) {
    private val peaks = DoubleArray(format.channels)
    private val squares = DoubleArray(format.channels)
    private var frames = 0L
    private var clipped = 0L
    override val bufferBytes: Long get() = format.channels * 16L
    override fun processBlock(samples: FloatArray, offsetFrames: Int, frames: Int) {
        require(frames.toLong() <= Long.MAX_VALUE - this.frames)
        var index = offsetFrames * format.channels
        repeat(frames) {
            var overload = false
            repeat(format.channels) { channel ->
                val value = samples[index++].toDouble()
                peaks[channel] = max(peaks[channel], abs(value))
                squares[channel] += value * value
                if (abs(value) > 1.0) overload = true
            }
            if (overload) clipped++
        }
        this.frames += frames
    }
    public fun levels(resetAfterRead: Boolean = false): PcmLevels {
        val result = PcmLevels(frames, peaks.map(::pcmFloat), squares.map { if (frames == 0L) 0f else pcmFloat(sqrt(it / frames)) }, clipped)
        if (resetAfterRead) reset()
        return result
    }
    override fun reset() { peaks.fill(0.0); squares.fill(0.0); frames = 0; clipped = 0 }
}
