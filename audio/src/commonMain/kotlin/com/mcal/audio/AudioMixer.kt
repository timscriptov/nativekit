package com.mcal.audio

import com.mcal.runtime.AsyncCloseable
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

public data class AudioMixerOptions(
    public val output: AudioStreamOptions = AudioStreamOptions(channels = 2),
    public val blockFrames: Int = 256,
    public val maximumChannels: Int = 32,
    public val maximumBufferBytes: Int = 8 * 1024 * 1024,
    public val gainDb: Double = 0.0,
    /** Null disables the mixer limiter; the device output still clips normalized PCM. */
    public val limiterThreshold: Float? = .98f,
    public val effects: List<PcmEffectSpec> = emptyList(),
    /** Extra silent input the SDK may append without source data; capped tails fade over five milliseconds. */
    public val maximumTailMillis: Int = 10000,
) {
    init {
        require(blockFrames in 16..4096 && maximumChannels in 1..64 && maximumBufferBytes in 0..64 * 1024 * 1024)
        gainFromDb(gainDb)
        require(limiterThreshold == null || limiterThreshold.isFinite() && limiterThreshold > 0 && limiterThreshold <= 1)
        require(effects.size <= 32 && maximumTailMillis in 0..60000)
    }
}
public data class AudioMixerChannelOptions(
    /** Capacity in source frames, separate from the converter's bounded lookahead history. */
    public val queueFrames: Int = 4800,
    public val gainDb: Double = 0.0,
    public val balance: Double = 0.0,
    public val paused: Boolean = false,
    public val muted: Boolean = false,
    public val conversion: PcmConversionOptions = PcmConversionOptions(),
    public val matrix: PcmChannelMatrix? = null,
    public val effects: List<PcmEffectSpec> = emptyList(),
    public val maximumTailMillis: Int = 10000,
) {
    init {
        require(queueFrames in 1..65536)
        gainFromDb(gainDb)
        require(balance.isFinite() && balance in -1.0..1.0)
        require(effects.size <= 32 && maximumTailMillis in 0..60000)
    }
}
public sealed interface AudioMixerChannelState {
    public data object Active : AudioMixerChannelState
    public data object Paused : AudioMixerChannelState
    public data object Finishing : AudioMixerChannelState
    /** The converted source and its effect tail have been submitted to the output. */
    public data object Finished : AudioMixerChannelState
    public data object Closed : AudioMixerChannelState
    public data class Failed(public val error: AudioException) : AudioMixerChannelState
}
public data class AudioMixerChannelStats(
    public val acceptedSourceFrames: Long,
    public val queuedSourceFrames: Int,
    public val renderedOutputFrames: Long,
    public val submittedOutputFrames: Long,
    public val paused: Boolean,
    public val muted: Boolean,
    public val convertedOutputFrames: Long,
    public val effectOutputFrames: Long,
    public val tailTruncated: Boolean,
)
/** Processing phase, independent of the device's running/suspended/error state. */
public enum class AudioMixerPhase { Active, Finishing, Finished, Failed, Closed }

internal class MixerPulse {
    private val generation = MutableStateFlow(0L)
    val value: Long get() = generation.value
    fun signal() { generation.update { it + 1 } }
    suspend fun changed(previous: Long) { generation.first { it != previous } }
}
private fun mixerBytes(output: AudioOutput, options: AudioMixerOptions, effects: PcmEffectPlan): Long =
    options.blockFrames * output.format.channels * 12L + output.format.channels * 16L + effects.bufferBytes + playbackBytes(output.queueFrames, options.blockFrames)

internal suspend fun openAudioMixer(
    lifetime: AudioLifetime, scope: CoroutineScope, options: AudioMixerOptions, openOutput: suspend () -> AudioOutput,
): AudioMixer = openAudioResource(lifetime, scope) {
    val output = openOutput()
    var lease: AudioLease? = null
    var mixer: AudioMixer? = null
    try {
        val effects = PcmEffectPlan(output.format, options.effects)
        val bytes = mixerBytes(output, options, effects)
        if (bytes > options.maximumBufferBytes) throw AudioException(AudioFailure.Limit, "Mixer storage budget exceeded")
        val allocated = lifetime.reserveBytes(bytes)
        lease = allocated
        // The compiled plan owns its snapshot; do not retain the caller's possibly mutable list.
        val created = AudioMixer(lifetime, scope, output, options.copy(effects = emptyList()), allocated, bytes, effects)
        mixer = created
        currentCoroutineContext().ensureActive()
        lifetime.create { created }
        created.start(); created
    } catch (error: Throwable) {
        withContext(NonCancellable) {
            try { mixer?.closeAndJoin() ?: output.closeAndJoin() }
            catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
            finally { lease?.release() }
        }
        throw error
    }
}

/** Runtime-owned mixing on a processing worker, never on a hardware callback.
 * Owns one device output and all logical channels. A starved channel contributes silence
 * alongside other sources; its future samples are retained rather than skipped.
 */
public class AudioMixer internal constructor(
    internal val lifetime: AudioLifetime,
    parent: CoroutineScope,
    private val output: AudioOutput,
    private val options: AudioMixerOptions,
    private val lease: AudioLease,
    baseBytes: Long,
    effectPlan: PcmEffectPlan,
) : AsyncCloseable {
    public val format: PcmFormat = output.format
    internal val lock = SynchronizedObject()
    internal val pulse = MixerPulse()
    private val channels = mutableListOf<AudioMixerChannel>()
    private val buses = mutableListOf<AudioMixerBus>()
    private var channelSlots = 0
    private var bytes = baseBytes
    public val bufferBytes: Long get() = synchronized(lock) { bytes }
    public val channelCount: Int get() = synchronized(lock) { channels.size }
    private var mixed: FloatArray? = FloatArray(options.blockFrames * format.channels)
    private var sums: DoubleArray? = DoubleArray(options.blockFrames * format.channels)
    private var gain: PcmGain? = PcmGain(format, options.gainDb)
    private var limiter: PcmPeakLimiter? = options.limiterThreshold?.let { PcmPeakLimiter(format, it) }
    private var meter: PcmLevelMeter? = PcmLevelMeter(format)
    private var effects: MixerEffects? = MixerEffects(effectPlan, options.maximumTailMillis)
    private val playbackClock = AudioPlaybackClock(output.queueFrames, options.blockFrames, options.maximumChannels)
    internal val playbackHistoryFrames: Int get() = synchronized(lock) { playbackClock.pendingFrames }
    // Large processor construction precedes attaching any jobs to the runtime.
    internal val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private var inputEnded = false
    private val mutablePhase = MutableStateFlow(AudioMixerPhase.Active)
    public val phase: StateFlow<AudioMixerPhase> = mutablePhase.asStateFlow()
    public val tailTruncated: Boolean get() = synchronized(lock) { alive(); checkNotNull(effects).truncated }
    private var failure: AudioException? = null
    private val completion = atomic<CompletableDeferred<Unit>?>(null)
    private val mutableState = MutableStateFlow(output.state.value)
    public val state: StateFlow<AudioStreamState> = mutableState.asStateFlow()
    private val worker = scope.launch(start = CoroutineStart.LAZY) {
        try {
            while (isActive) {
                val previous = pulse.value
                stats()
                val batch = synchronized(lock) { alive(); render() }
                if (batch.consumed) pulse.signal()
                var offset = 0
                while (offset < batch.frames) {
                    var free = synchronized(lock) { alive(); playbackClock.freeFrames }
                    if (free == 0) {
                        stats()
                        free = synchronized(lock) { alive(); playbackClock.freeFrames }
                        if (free == 0) { delay(1); continue }
                    }
                    val requested = minOf(batch.frames - offset, free)
                    val accepted = output.write(batch.samples, offset, requested)
                    if (accepted !in 1..requested) throw AudioException(AudioFailure.Backend, "Output returned an invalid frame count")
                    synchronized(lock) {
                        alive(); playbackClock.record(accepted, batch.positions, offset)
                        publish(batch, offset + accepted)
                    }
                    offset += accepted
                }
                synchronized(lock) {
                    alive()
                    if (batch.frames == 0) publish(batch, 0)
                    if (batch.ended && mutablePhase.value != AudioMixerPhase.Finished) {
                        mutablePhase.value = AudioMixerPhase.Finished; pulse.signal()
                    }
                }
                if (batch.frames == 0) pulse.changed(previous) else yield()
            }
        } catch (error: CancellationException) { throw error }
        catch (error: Throwable) { fail(error as? AudioException ?: AudioException(AudioFailure.Internal, "Audio mixing failed", error)) }
    }
    private val observer = scope.launch(start = CoroutineStart.LAZY) {
        output.state.collect { value ->
            when (value) {
                is AudioStreamState.Failed -> fail(value.error)
                AudioStreamState.Closed -> fail(AudioException(AudioFailure.DeviceLost, "Mixer output closed unexpectedly"))
                else -> synchronized(lock) { if (completion.value == null && failure == null) mutableState.value = value }
            }
        }
    }
    internal fun start() { worker.start(); observer.start() }
    internal fun alive() {
        if (completion.value != null || lifetime.isClosing || !scope.isActive) throw closed()
        failure?.let { throw it }
    }
    public suspend fun openChannel(format: PcmFormat, options: AudioMixerChannelOptions = AudioMixerChannelOptions(), bus: AudioMixerBus? = null): AudioMixerChannel =
        openAudioResource(lifetime, scope) {
            synchronized(lock) {
                alive()
                if (inputEnded) throw AudioException(AudioFailure.InvalidInput, "Mixer input has ended")
                bus?.checkOwner(this@AudioMixer)
                if (channelSlots >= this@AudioMixer.options.maximumChannels) throw AudioException(AudioFailure.Limit, "Mixer channel limit reached")
                if (this@AudioMixer.format.channels != 2 && options.balance != 0.0)
                    throw AudioException(AudioFailure.Unsupported, "Balance requires stereo output")
                val matrix = options.matrix ?: PcmChannelMatrix.default(format.channels, this@AudioMixer.format.channels)
                require(matrix.inputChannels == format.channels && matrix.outputChannels == this@AudioMixer.format.channels)
                val conversionBytes = pcmConversionBytes(format, this@AudioMixer.format, options.conversion, matrix)
                val effects = PcmEffectPlan(this@AudioMixer.format, options.effects)
                if (conversionBytes > options.conversion.maximumBufferBytes) throw AudioException(AudioFailure.Limit, "Converter storage budget exceeded")
                val amount = conversionBytes + options.queueFrames * format.channels * 4L +
                    this@AudioMixer.options.blockFrames * this@AudioMixer.format.channels * 4L + this@AudioMixer.format.channels * 16L + effects.bufferBytes
                if (amount > this@AudioMixer.options.maximumBufferBytes - bytes) throw AudioException(AudioFailure.Limit, "Mixer storage budget exceeded")
                val storage = lifetime.reserveBytes(amount)
                channelSlots++; bytes += amount
                Allocation(matrix, effects, AudioLease { synchronized(lock) { channelSlots--; bytes -= amount; storage.release(); pulse.signal() } })
            }.let { allocation ->
                var source: AudioMixerChannel? = null
                try {
                    // Coefficient construction must not hold either the mixer or runtime registry lock.
                    val created = AudioMixerChannel(this@AudioMixer, format, options, allocation.matrix, allocation.effects, allocation.lease, this@AudioMixer.options.blockFrames)
                    created.bus = bus
                    source = created
                    currentCoroutineContext().ensureActive()
                    synchronized(lock) {
                        alive()
                        if (inputEnded) throw AudioException(AudioFailure.InvalidInput, "Mixer input has ended")
                        bus?.checkOwner(this@AudioMixer)
                        lifetime.create { created }; playbackClock.attach(created); channels += created
                    }
                    pulse.signal()
                    created
                } catch (error: Throwable) {
                    withContext(NonCancellable) {
                        try { source?.closeAndJoin() }
                        catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
                        finally { allocation.lease.release() }
                    }
                    throw error
                }
            }
        }
    /** A single-level group processed after its channels and before the master chain. */
    public fun openBus(options: AudioMixerBusOptions = AudioMixerBusOptions()): AudioMixerBus = synchronized(lock) {
        alive()
        if (inputEnded) throw AudioException(AudioFailure.InvalidInput, "Mixer input has ended")
        if (buses.size >= 64) throw AudioException(AudioFailure.Limit, "Mixer bus limit reached")
        val plan = PcmEffectPlan(format, options.effects)
        val storage = reserveStorage(this.options.blockFrames * format.channels * 12L + format.channels * 16L + plan.bufferBytes)
        try {
            AudioMixerBus(this, options, plan, this.options.blockFrames, storage).also { buses += it }
        } catch (error: Throwable) { storage.release(); throw error }
    }
    internal fun reserveStorage(amount: Long): AudioLease {
        alive()
        if (amount > options.maximumBufferBytes - bytes) throw AudioException(AudioFailure.Limit, "Mixer storage budget exceeded")
        val storage = lifetime.reserveBytes(amount)
        bytes += amount
        return AudioLease { synchronized(lock) { bytes -= amount; storage.release() } }
    }
    internal fun removeBus(bus: AudioMixerBus) { buses.removeAll { it === bus } }
    internal fun hasChannels(bus: AudioMixerBus): Boolean = channels.any { it.bus === bus }
    private var replacementEffects: AudioLease? = null
    /** Atomically changes future blocks, discarding the old DSP history and tail.
     * Queued device samples and source playback positions are preserved.
     */
    public fun replaceEffects(specifications: List<PcmEffectSpec>, maximumTailMillis: Int = options.maximumTailMillis) {
        val plan = PcmEffectPlan(format, specifications)
        synchronized(lock) {
            alive()
            if (inputEnded) throw AudioException(AudioFailure.InvalidInput, "Mixer input has ended")
            val storage = reserveStorage(plan.bufferBytes)
            try {
                val replacement = MixerEffects(plan, maximumTailMillis)
                effects = replacement; replacementEffects?.release(); replacementEffects = storage
                pulse.signal()
            } catch (error: Throwable) { storage.release(); throw error }
        }
    }
    private data class Allocation(val matrix: PcmChannelMatrix, val effects: PcmEffectPlan, val lease: AudioLease)
    public fun setGainDb(gainDb: Double, rampFrames: Int = 0) { synchronized(lock) { alive(); checkNotNull(gain).setGainDb(gainDb, rampFrames) } }
    public fun levels(resetAfterRead: Boolean = false): PcmLevels = synchronized(lock) { alive(); checkNotNull(meter).levels(resetAfterRead) }
    public suspend fun stats(): AudioStats {
        synchronized(lock) { alive() }
        val stats = output.stats()
        synchronized(lock) { alive(); playbackClock.observe(stats) }
        return stats
    }
    internal suspend fun playback(source: AudioMixerChannel): AudioPlaybackPosition {
        synchronized(lock) { source.alive() }
        val stats = stats()
        return synchronized(lock) { source.alive(); source.playbackPosition(stats, playbackClock.clockNanos) }
    }
    /** Ends accepted input in all sources. Resume paused sources before draining.
     * Unaccepted caller data is not retained; await producers before calling this method.
     */
    public fun finish() { synchronized(lock) {
        alive()
        if (!inputEnded) {
            inputEnded = true
            val snapshot = channels.toList()
            mutablePhase.value = AudioMixerPhase.Finishing
            for (source in snapshot) source.endInput()
            pulse.signal()
        }
    } }
    /** After finish(), waits for source and master tails and then the OS render callback.
     * Otherwise snapshots already-submitted output, excluding not-yet-rendered source queues.
     */
    public suspend fun drain() {
        val finishing = synchronized(lock) { alive(); inputEnded }
        if (finishing) while (true) {
            val previous = pulse.value
            if (synchronized(lock) { alive(); mutablePhase.value == AudioMixerPhase.Finished }) break
            pulse.changed(previous)
        }
        output.drain(); synchronized(lock) { alive() }
    }
    internal suspend fun drain(source: AudioMixerChannel) = coroutineScope {
        val draining = async { output.drain() }
        try {
            select<Unit> { draining.onAwait { }; source.terminal.onAwait { throw it } }
            synchronized(lock) { source.alive() }
        } finally { draining.cancelAndJoin() }
    }
    internal fun retire(source: AudioMixerChannel) {
        playbackClock.detach(source)
        channels.removeAll { it === source }
        lifetime.retire(source); pulse.signal()
    }
    private data class Batch(val samples: FloatArray, val frames: Int, val positions: List<MixerPosition>, val consumed: Boolean, val ended: Boolean)
    private fun publish(batch: Batch, end: Int) {
        for (position in batch.positions) position.source.submitted(
            position.frames - position.blockFrames + minOf(end, position.blockFrames),
            position.converted - position.blockConverted + minOf(end, position.blockConverted),
            position.ended && end == batch.frames,
        )
    }
    private fun render(): Batch {
        val mixed = checkNotNull(mixed); val sums = checkNotNull(sums)
        sums.fill(0.0)
        var frames = 0
        var consumed = false
        val positions = mutableListOf<MixerPosition>()
        val prepared = mutableListOf<AudioMixerChannel>()
        var targetFrames = 0
        for (source in channels) {
            if (!source.canRender) continue
            targetFrames = maxOf(targetFrames, source.prepare())
            consumed = consumed || source.lastConsumed > 0
            prepared += source
        }
        if (prepared.any { it.needsEndTail }) targetFrames = options.blockFrames
        for (bus in buses) bus.beginBlock()
        for (source in prepared) {
            val count = source.render(targetFrames)
            frames = maxOf(frames, count)
            val pcm = source.samples
            val bus = source.bus
            if (bus == null) for (index in 0 until count * format.channels) sums[index] += pcm[index]
            else bus.add(pcm, count)
            positions += MixerPosition(source, source.renderedFrames, source.convertedFrames, source.renderEnded, count, source.preparedFrames)
        }
        val busFrames = if (buses.any { bus -> bus.hasTail && channels.filter { it.bus === bus }.all { it.renderEnded } }) options.blockFrames else frames
        for (bus in buses) {
            val count = bus.render(busFrames)
            frames = maxOf(frames, count)
            for (index in 0 until count * format.channels) sums[index] += bus.samples[index]
        }
        for (index in 0 until frames * format.channels) mixed[index] = pcmFloat(sums[index])
        val effects = checkNotNull(effects)
        effects.processInput(mixed, frames)
        val sourcesEnded = channelSlots == channels.size && channels.all { it.renderEnded } && buses.all { !it.hasTail }
        // A short producer write is not EOF. Preserve master history while input is live.
        frames = effects.appendTail(mixed, frames, if (sourcesEnded) options.blockFrames else frames)
        checkNotNull(gain).process(mixed, frames = frames)
        limiter?.process(mixed, frames = frames)
        checkNotNull(meter).process(mixed, frames = frames)
        val ended = inputEnded && sourcesEnded && !effects.hasTail
        return Batch(mixed, frames, positions, consumed, ended)
    }
    private fun fail(error: AudioException) {
        synchronized(lock) {
            if (completion.value != null || failure != null || lifetime.isClosing) return
            failure = error
            val snapshot = channels.toList()
            mutableState.value = AudioStreamState.Failed(error)
            mutablePhase.value = AudioMixerPhase.Failed
            for (source in snapshot) source.fail(error)
            pulse.signal()
        }
        worker.cancel()
    }
    override suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
        val fresh = CompletableDeferred<Unit>()
        if (!completion.compareAndSet(null, fresh)) { checkNotNull(completion.value).await(); return@withContext }
        var error: Throwable? = null
        suspend fun dispose(block: suspend () -> Unit) {
            try { block() } catch (next: Throwable) { if (error == null) error = next else if (error !== next) error!!.addSuppressed(next) }
        }
        scope.cancel(); pulse.signal()
        dispose { scope.coroutineContext[Job]?.join() }
        dispose { output.closeAndJoin() }
        synchronized(lock) {
            playbackClock.clear()
            for (source in channels.toList()) source.closeLocked()
            for (bus in buses.toList()) bus.closeLocked()
            replacementEffects?.release(); replacementEffects = null
            mixed = null; sums = null; gain = null; limiter = null; meter = null; effects = null; bytes = 0
            lease.release(); lifetime.retire(this@AudioMixer)
            if (failure == null) mutableState.value = AudioStreamState.Closed
            mutablePhase.value = AudioMixerPhase.Closed
        }
        error?.let { fresh.completeExceptionally(it) } ?: fresh.complete(Unit)
        fresh.await()
    }
}

/** Source-rate PCM queued into its owning mixer. Controls affect the next processing block;
 * samples already rendered/submitted cannot be retracted. Close discards remaining source data.
 */
public class AudioMixerChannel internal constructor(
    private val owner: AudioMixer,
    public val format: PcmFormat,
    options: AudioMixerChannelOptions,
    matrix: PcmChannelMatrix,
    effectPlan: PcmEffectPlan,
    private val lease: AudioLease,
    private val blockFrames: Int,
) : AsyncCloseable {
    internal var bus: AudioMixerBus? = null
    public val queueFrames: Int = options.queueFrames
    private var queue: FloatArray? = FloatArray(queueFrames * format.channels)
    private var converter: PcmConverter? = PcmConverter(format, owner.format, options.conversion, matrix)
    private var buffer: FloatArray? = FloatArray(blockFrames * owner.format.channels)
    internal val samples: FloatArray get() = checkNotNull(buffer)
    private var gain: PcmGain? = PcmGain(owner.format, options.gainDb)
    private var balance: PcmStereoBalance? = if (owner.format.channels == 2) PcmStereoBalance(owner.format, options.balance) else null
    private var meter: PcmLevelMeter? = PcmLevelMeter(owner.format)
    private var effects: MixerEffects? = MixerEffects(effectPlan, options.maximumTailMillis)
    private val defaultTailMillis = options.maximumTailMillis
    private var replacementEffects: AudioLease? = null
    /** Replaces DSP history at the next block; accepted PCM and device playback are preserved. */
    public fun replaceEffects(specifications: List<PcmEffectSpec>, maximumTailMillis: Int = defaultTailMillis) {
        val plan = PcmEffectPlan(owner.format, specifications)
        synchronized(owner.lock) {
            alive()
            if (ending) throw AudioException(AudioFailure.InvalidInput, "Audio source has ended")
            val storage = owner.reserveStorage(plan.bufferBytes)
            try {
                val replacement = MixerEffects(plan, maximumTailMillis)
                effects = replacement; replacementEffects?.release(); replacementEffects = storage
                owner.pulse.signal()
            } catch (error: Throwable) { storage.release(); throw error }
        }
    }
    /** Routes future processing blocks. A null bus routes directly to the master. */
    public fun setBus(bus: AudioMixerBus?) { synchronized(owner.lock) {
        alive(); bus?.checkOwner(owner); this.bus = bus; owner.pulse.signal()
    } }
    private var head = 0
    private var queued = 0
    private var accepted = 0L
    internal var renderedFrames = 0L
        private set
    internal var lastConsumed = 0
        private set
    private var submittedFrames = 0L
    internal val convertedFrames: Long get() = checkNotNull(converter).outputFramesProduced
    private var submittedConverted = 0L
    internal var renderEnded = false
        private set
    private var submittedEnded = false
    internal var preparedFrames = 0
        private set
    internal var clockSlot: Int = -1
    private var processedOutput = 0L
    private var processedConverted = 0L
    internal val needsEndTail: Boolean get() = checkNotNull(converter).finished && checkNotNull(effects).hasTail
    private var paused = options.paused
    private var muted = options.muted
    private var ending = false
    private var closed = false
    private var failure: AudioException? = null
    private val writers = Mutex()
    internal val terminal = CompletableDeferred<AudioException>()
    private val mutableState = MutableStateFlow<AudioMixerChannelState>(if (paused) AudioMixerChannelState.Paused else AudioMixerChannelState.Active)
    public val state: StateFlow<AudioMixerChannelState> = mutableState.asStateFlow()
    internal val canRender: Boolean get() = !closed && !paused && !renderEnded
    internal fun alive() { if (closed) throw closed(); owner.alive(); failure?.let { throw it } }

    /** Same whole-frame/finite-prefix contract as AudioOutput.write, in this source's format. */
    public suspend fun write(samples: FloatArray, offsetFrames: Int = 0, frames: Int = samples.size / format.channels - offsetFrames): Int {
        requireFrames(samples, format.channels, offsetFrames, frames); requireFinite(samples, format.channels, offsetFrames, frames)
        return writers.withLock {
            while (true) {
                currentCoroutineContext().ensureActive()
                val previous = owner.pulse.value
                val count = synchronized(owner.lock) {
                    alive()
                    if (ending) throw AudioException(AudioFailure.InvalidInput, "Audio source has ended")
                    if (frames == 0) return@withLock 0
                    val count = minOf(frames, queueFrames - queued)
                    require(count.toLong() <= Long.MAX_VALUE - accepted)
                    convertedFrameCount(accepted + count, format.sampleRate, owner.format.sampleRate)
                    val queue = checkNotNull(queue)
                    for (frame in 0 until count) {
                        val target = (head + queued + frame) % queueFrames * format.channels
                        samples.copyInto(queue, target, (offsetFrames + frame) * format.channels, (offsetFrames + frame + 1) * format.channels)
                    }
                    queued += count; accepted += count
                    count
                }
                if (count > 0) { owner.pulse.signal(); return@withLock count }
                owner.pulse.changed(previous)
            }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        }
    }
    public suspend fun writeFully(samples: FloatArray, offsetFrames: Int = 0, frames: Int = samples.size / format.channels - offsetFrames) {
        requireFrames(samples, format.channels, offsetFrames, frames); requireFinite(samples, format.channels, offsetFrames, frames)
        var offset = 0
        if (frames == 0) write(samples, offsetFrames, 0)
        while (offset < frames) offset += write(samples, offsetFrames + offset, frames - offset)
    }
    /** Ends input without discarding buffered samples. Use drain to wait for playback into the OS callback. */
    public suspend fun finish() { writers.withLock { synchronized(owner.lock) { alive(); endInput() } } }
    internal fun endInput() { if (!closed) { ending = true; updateState(); owner.pulse.signal() } }
    /** Waits for the accepted source prefix to reach the OS render callback. After finish(),
     * includes the source's effect tail. Shared master tails require mixer.finish()/drain().
     * Resampling needs future input for lookahead, or finish() to flush. Does not wait for speakers.
     */
    public suspend fun drain() {
        val (target, end) = synchronized(owner.lock) { alive(); convertedFrameCount(accepted, format.sampleRate, owner.format.sampleRate) to ending }
        if (target == 0L && !end) return
        while (true) {
            val previous = owner.pulse.value
            if (synchronized(owner.lock) { alive(); if (end) submittedEnded else submittedConverted >= target }) break
            owner.pulse.changed(previous)
        }
        owner.drain(this)
    }
    public fun setPaused(value: Boolean) { synchronized(owner.lock) { alive(); paused = value; updateState(); owner.pulse.signal() } }
    public fun setMuted(value: Boolean) { synchronized(owner.lock) { alive(); muted = value } }
    public fun setGainDb(gainDb: Double, rampFrames: Int = 0) { synchronized(owner.lock) { alive(); checkNotNull(gain).setGainDb(gainDb, rampFrames) } }
    public fun setBalance(value: Double) {
        require(value.isFinite() && value in -1.0..1.0)
        synchronized(owner.lock) {
            alive()
            if (balance == null && value != 0.0) throw AudioException(AudioFailure.Unsupported, "Balance requires stereo output")
            balance?.setBalance(value)
        }
    }
    public fun stats(): AudioMixerChannelStats = synchronized(owner.lock) {
        alive()
        val effects = checkNotNull(effects)
        AudioMixerChannelStats(accepted, queued, renderedFrames, submittedFrames, paused, muted, convertedFrames, effects.appendedFrames, effects.truncated)
    }
    public fun levels(resetAfterRead: Boolean = false): PcmLevels = synchronized(owner.lock) { alive(); checkNotNull(meter).levels(resetAfterRead) }
    /** Fresh device-processing position. Does not advance merely because samples were queued. */
    public suspend fun playback(): AudioPlaybackPosition = owner.playback(this)
    internal fun advancePlayback(converted: Boolean) { processedOutput++; if (converted) processedConverted++ }
    internal fun playbackPosition(stats: AudioStats, clock: Long): AudioPlaybackPosition {
        val source = playbackSourceFrames(processedConverted, format.sampleRate, owner.format.sampleRate, accepted)
        return AudioPlaybackPosition(source, audioFrameNanos(source, format.sampleRate), processedConverted, processedOutput,
            accepted - source, renderedFrames - processedOutput, maxOf(0, stats.latencyNanos), clock,
            ending && submittedEnded && processedOutput == renderedFrames)
    }
    internal fun prepare(): Int {
        val converter = checkNotNull(converter); val samples = checkNotNull(buffer); val queue = checkNotNull(queue)
        var frames = 0
        var consumed = 0
        while (frames < blockFrames && !converter.finished) {
            val contiguous = minOf(queued, queueFrames - head)
            val result = converter.process(queue, samples, head, contiguous, frames, blockFrames - frames, ending && contiguous == queued)
            head = (head + result.consumedFrames) % queueFrames; queued -= result.consumedFrames; frames += result.producedFrames
            consumed += result.consumedFrames
            if (result.consumedFrames == 0 && result.producedFrames == 0) break
        }
        checkNotNull(effects).processInput(samples, frames)
        preparedFrames = frames
        lastConsumed = consumed
        return frames
    }
    internal fun render(targetFrames: Int): Int {
        val samples = checkNotNull(buffer)
        val effects = checkNotNull(effects)
        val frames = effects.appendTail(samples, preparedFrames, maxOf(preparedFrames, targetFrames))
        if (frames.toLong() > Long.MAX_VALUE - renderedFrames) throw AudioException(AudioFailure.Limit, "Audio source timeline is too long")
        renderedFrames += frames
        renderEnded = checkNotNull(converter).finished && !effects.hasTail
        checkNotNull(gain).process(samples, frames = frames); balance?.process(samples, frames = frames)
        if (muted) samples.fill(0f, 0, frames * owner.format.channels)
        checkNotNull(meter).process(samples, frames = frames)
        return frames
    }
    internal fun submitted(position: Long, converted: Long, ended: Boolean) {
        if (closed) return
        val changed = submittedFrames != position || submittedEnded != ended
        submittedFrames = position
        submittedConverted = converted; submittedEnded = ended
        if (updateState() || changed) owner.pulse.signal()
    }
    private fun updateState(): Boolean {
        val next = when {
            ending && submittedEnded -> AudioMixerChannelState.Finished
            paused -> AudioMixerChannelState.Paused
            ending -> AudioMixerChannelState.Finishing
            else -> AudioMixerChannelState.Active
        }
        val changed = next != mutableState.value
        mutableState.value = next
        return changed
    }
    internal fun fail(error: AudioException) {
        if (closed) return
        failure = error; terminal.complete(error); mutableState.value = AudioMixerChannelState.Failed(error)
    }
    internal fun closeLocked() {
        if (closed) return
        closed = true
        queue = null; converter = null; buffer = null; gain = null; balance = null; meter = null; effects = null; queued = 0
        replacementEffects?.release(); replacementEffects = null; bus = null
        owner.retire(this); lease.release(); terminal.complete(closed())
        mutableState.value = AudioMixerChannelState.Closed
    }
    override suspend fun closeAndJoin(): Unit = withContext(NonCancellable) { synchronized(owner.lock) { closeLocked() } }
}

private fun convertedFrameCount(frames: Long, inputRate: Int, outputRate: Int): Long {
    val whole = frames / inputRate
    val remainder = (frames % inputRate * outputRate + inputRate - 1) / inputRate
    if (whole > (Long.MAX_VALUE - remainder) / outputRate) throw AudioException(AudioFailure.Limit, "Audio source timeline is too long")
    return whole * outputRate + remainder
}
