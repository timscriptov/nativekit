package com.mcal.audio

import com.mcal.runtime.AsyncCloseable
import kotlinx.atomicfu.locks.synchronized

public data class AudioMixerBusOptions(
    public val gainDb: Double = 0.0,
    public val muted: Boolean = false,
    public val effects: List<PcmEffectSpec> = emptyList(),
    public val maximumTailMillis: Int = 10000,
) {
    init {
        gainFromDb(gainDb)
        require(effects.size <= 32 && maximumTailMillis in 0..60000)
    }
}

/** A bounded group of channels feeding the master. Buses cannot feed other buses.
 * Muting consumes input and advances DSP history. Group tails belong to mixer.drain(),
 * while channel playback positions describe each channel before shared bus processing.
 */
public class AudioMixerBus internal constructor(
    private val owner: AudioMixer,
    options: AudioMixerBusOptions,
    plan: PcmEffectPlan,
    blockFrames: Int,
    private val lease: AudioLease,
) : AsyncCloseable {
    private var buffer: FloatArray? = FloatArray(blockFrames * owner.format.channels)
    private var sums: DoubleArray? = DoubleArray(blockFrames * owner.format.channels)
    internal val samples: FloatArray get() = checkNotNull(buffer)
    private var gain: PcmGain? = PcmGain(owner.format, options.gainDb)
    private var meter: PcmLevelMeter? = PcmLevelMeter(owner.format)
    private var effects: MixerEffects? = MixerEffects(plan, options.maximumTailMillis)
    private val defaultTailMillis = options.maximumTailMillis
    private var replacementEffects: AudioLease? = null
    private var muted = options.muted
    private var closed = false
    private var frames = 0
    internal val hasTail: Boolean get() = checkNotNull(effects).hasTail
    internal fun checkOwner(owner: AudioMixer) {
        if (closed) throw closed()
        require(this.owner === owner) { "Bus belongs to a different mixer" }
    }
    private fun alive() { checkOwner(owner); owner.alive() }
    public fun setGainDb(gainDb: Double, rampFrames: Int = 0) { synchronized(owner.lock) {
        alive(); checkNotNull(gain).setGainDb(gainDb, rampFrames)
    } }
    public fun setMuted(value: Boolean) { synchronized(owner.lock) { alive(); muted = value } }
    public fun levels(resetAfterRead: Boolean = false): PcmLevels = synchronized(owner.lock) {
        alive(); checkNotNull(meter).levels(resetAfterRead)
    }
    public fun replaceEffects(specifications: List<PcmEffectSpec>, maximumTailMillis: Int = defaultTailMillis) {
        val plan = PcmEffectPlan(owner.format, specifications)
        synchronized(owner.lock) {
            alive()
            val storage = owner.reserveStorage(plan.bufferBytes)
            try {
                val replacement = MixerEffects(plan, maximumTailMillis)
                effects = replacement; replacementEffects?.release(); replacementEffects = storage
                owner.pulse.signal()
            } catch (error: Throwable) { storage.release(); throw error }
        }
    }
    internal fun beginBlock() { frames = 0; checkNotNull(sums).fill(0.0) }
    internal fun add(samples: FloatArray, frames: Int) {
        val sums = checkNotNull(sums)
        for (index in 0 until frames * owner.format.channels) sums[index] += samples[index]
        this.frames = maxOf(this.frames, frames)
    }
    internal fun render(capacity: Int, sourcesEnded: Boolean): Int {
        val samples = samples; val sums = checkNotNull(sums); val effects = checkNotNull(effects)
        for (index in 0 until frames * owner.format.channels) samples[index] = pcmFloat(sums[index])
        effects.processInput(samples, frames)
        frames = effects.appendTail(samples, frames, if (sourcesEnded) capacity else frames)
        checkNotNull(gain).process(samples, frames = frames)
        if (muted) samples.fill(0f, 0, frames * owner.format.channels)
        checkNotNull(meter).process(samples, frames = frames)
        return frames
    }
    internal fun closeLocked() {
        if (closed) return
        closed = true
        buffer = null; sums = null; gain = null; meter = null; effects = null
        replacementEffects?.release(); replacementEffects = null
        owner.removeBus(this); lease.release(); owner.pulse.signal()
    }
    /** Detach or close attached channels first. Closing discards this bus's remaining tail. */
    override suspend fun closeAndJoin() { synchronized(owner.lock) {
        if (closed) return
        owner.alive()
        if (owner.hasChannels(this)) throw AudioException(AudioFailure.InvalidInput, "Bus still has attached channels")
        closeLocked()
    } }
}
