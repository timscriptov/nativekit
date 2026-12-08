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
) {
    init {
        require(blockFrames in 16..4096 && maximumChannels in 1..64 && maximumBufferBytes in 0..64 * 1024 * 1024)
        gainFromDb(gainDb)
        require(limiterThreshold == null || limiterThreshold.isFinite() && limiterThreshold > 0 && limiterThreshold <= 1)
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
) {
    init {
        require(queueFrames in 1..65536)
        gainFromDb(gainDb)
        require(balance.isFinite() && balance in -1.0..1.0)
    }
}
public sealed interface AudioMixerChannelState {
    public data object Active : AudioMixerChannelState
    public data object Paused : AudioMixerChannelState
    public data object Finishing : AudioMixerChannelState
    /** All source frames, including the converter's final frames, have been submitted to the output. */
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
)

internal class MixerPulse {
    private val generation = MutableStateFlow(0L)
    val value: Long get() = generation.value
    fun signal() { generation.update { it + 1 } }
    suspend fun changed(previous: Long) { generation.first { it != previous } }
}
private fun mixerBytes(format: PcmFormat, options: AudioMixerOptions): Long = options.blockFrames * format.channels * 12L + format.channels * 16L

internal suspend fun openAudioMixer(
    lifetime: AudioLifetime, scope: CoroutineScope, options: AudioMixerOptions, openOutput: suspend () -> AudioOutput,
): AudioMixer = openAudioResource(lifetime, scope) {
    val output = openOutput()
    var lease: AudioLease? = null
    var mixer: AudioMixer? = null
    try {
        val bytes = mixerBytes(output.format, options)
        if (bytes > options.maximumBufferBytes) throw AudioException(AudioFailure.Limit, "Mixer storage budget exceeded")
        val allocated = lifetime.reserveBytes(bytes)
        lease = allocated
        val created = lifetime.create { AudioMixer(lifetime, scope, output, options, allocated, bytes) }
        mixer = created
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
) : AsyncCloseable {
    public val format: PcmFormat = output.format
    internal val lock = SynchronizedObject()
    internal val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    internal val pulse = MixerPulse()
    private val channels = mutableListOf<AudioMixerChannel>()
    private var channelSlots = 0
    private var bytes = baseBytes
    public val bufferBytes: Long get() = synchronized(lock) { bytes }
    public val channelCount: Int get() = synchronized(lock) { channels.size }
    private var mixed: FloatArray? = FloatArray(options.blockFrames * format.channels)
    private var sums: DoubleArray? = DoubleArray(options.blockFrames * format.channels)
    private var gain: PcmGain? = PcmGain(format, options.gainDb)
    private var limiter: PcmPeakLimiter? = options.limiterThreshold?.let { PcmPeakLimiter(format, it) }
    private var meter: PcmLevelMeter? = PcmLevelMeter(format)
    private var failure: AudioException? = null
    private val completion = atomic<CompletableDeferred<Unit>?>(null)
    private val mutableState = MutableStateFlow(output.state.value)
    public val state: StateFlow<AudioStreamState> = mutableState.asStateFlow()
    private val worker = scope.launch(start = CoroutineStart.LAZY) {
        try {
            while (isActive) {
                val previous = pulse.value
                val batch = synchronized(lock) { alive(); render() }
                if (batch.consumed) pulse.signal()
                if (batch.frames > 0) output.writeFully(batch.samples, frames = batch.frames)
                synchronized(lock) {
                    alive()
                    for ((source, position) in batch.positions) source.submitted(position)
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
    public suspend fun openChannel(format: PcmFormat, options: AudioMixerChannelOptions = AudioMixerChannelOptions()): AudioMixerChannel =
        openAudioResource(lifetime, scope) {
            synchronized(lock) {
                alive()
                if (channelSlots >= this@AudioMixer.options.maximumChannels) throw AudioException(AudioFailure.Limit, "Mixer channel limit reached")
                if (this@AudioMixer.format.channels != 2 && options.balance != 0.0)
                    throw AudioException(AudioFailure.Unsupported, "Balance requires stereo output")
                val matrix = options.matrix ?: PcmChannelMatrix.default(format.channels, this@AudioMixer.format.channels)
                require(matrix.inputChannels == format.channels && matrix.outputChannels == this@AudioMixer.format.channels)
                val conversionBytes = pcmConversionBytes(format, this@AudioMixer.format, options.conversion, matrix)
                if (conversionBytes > options.conversion.maximumBufferBytes) throw AudioException(AudioFailure.Limit, "Converter storage budget exceeded")
                val amount = conversionBytes + options.queueFrames * format.channels * 4L +
                    this@AudioMixer.options.blockFrames * this@AudioMixer.format.channels * 4L + this@AudioMixer.format.channels * 16L
                if (amount > this@AudioMixer.options.maximumBufferBytes - bytes) throw AudioException(AudioFailure.Limit, "Mixer storage budget exceeded")
                val storage = lifetime.reserveBytes(amount)
                channelSlots++; bytes += amount
                Allocation(matrix, AudioLease { synchronized(lock) { channelSlots--; bytes -= amount; storage.release() } })
            }.let { allocation ->
                var source: AudioMixerChannel? = null
                try {
                    // Coefficient construction must not hold either the mixer or runtime registry lock.
                    val created = AudioMixerChannel(this@AudioMixer, format, options, allocation.matrix, allocation.lease, this@AudioMixer.options.blockFrames)
                    source = created
                    currentCoroutineContext().ensureActive()
                    synchronized(lock) { alive(); lifetime.create { created }; channels += created }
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
    private data class Allocation(val matrix: PcmChannelMatrix, val lease: AudioLease)
    public fun setGainDb(gainDb: Double, rampFrames: Int = 0) { synchronized(lock) { alive(); checkNotNull(gain).setGainDb(gainDb, rampFrames) } }
    public fun levels(resetAfterRead: Boolean = false): PcmLevels = synchronized(lock) { alive(); checkNotNull(meter).levels(resetAfterRead) }
    public suspend fun stats(): AudioStats { synchronized(lock) { alive() }; return output.stats() }
    /** Snapshot of all frames already rendered into the device output, excluding not-yet-rendered source queues. */
    public suspend fun drain() { synchronized(lock) { alive() }; output.drain(); synchronized(lock) { alive() } }
    internal suspend fun drain(source: AudioMixerChannel) = coroutineScope {
        val draining = async { output.drain() }
        try {
            select<Unit> { draining.onAwait { }; source.terminal.onAwait { throw it } }
            synchronized(lock) { source.alive() }
        } finally { draining.cancelAndJoin() }
    }
    internal fun retire(source: AudioMixerChannel) {
        channels.removeAll { it === source }
        lifetime.retire(source); pulse.signal()
    }
    private data class Batch(val samples: FloatArray, val frames: Int, val positions: List<Pair<AudioMixerChannel, Long>>, val consumed: Boolean)
    private fun render(): Batch {
        val mixed = checkNotNull(mixed); val sums = checkNotNull(sums)
        sums.fill(0.0)
        var frames = 0
        var consumed = false
        val positions = mutableListOf<Pair<AudioMixerChannel, Long>>()
        for (source in channels) {
            if (!source.canRender) continue
            val count = source.render()
            consumed = consumed || source.lastConsumed > 0
            frames = maxOf(frames, count)
            val pcm = source.samples
            for (index in 0 until count * format.channels) sums[index] += pcm[index]
            positions += source to source.renderedFrames
        }
        for (index in 0 until frames * format.channels) mixed[index] = pcmFloat(sums[index])
        checkNotNull(gain).process(mixed, frames = frames)
        limiter?.process(mixed, frames = frames)
        checkNotNull(meter).process(mixed, frames = frames)
        return Batch(mixed, frames, positions, consumed)
    }
    private fun fail(error: AudioException) {
        synchronized(lock) {
            if (completion.value != null || failure != null || lifetime.isClosing) return
            failure = error
            val snapshot = channels.toList()
            mutableState.value = AudioStreamState.Failed(error)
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
            for (source in channels.toList()) source.closeLocked()
            mixed = null; sums = null; gain = null; limiter = null; meter = null; bytes = 0
            lease.release(); lifetime.retire(this@AudioMixer)
            if (failure == null) mutableState.value = AudioStreamState.Closed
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
    private val lease: AudioLease,
    private val blockFrames: Int,
) : AsyncCloseable {
    public val queueFrames: Int = options.queueFrames
    private var queue: FloatArray? = FloatArray(queueFrames * format.channels)
    private var converter: PcmConverter? = PcmConverter(format, owner.format, options.conversion, matrix)
    private var buffer: FloatArray? = FloatArray(blockFrames * owner.format.channels)
    internal val samples: FloatArray get() = checkNotNull(buffer)
    private var gain: PcmGain? = PcmGain(owner.format, options.gainDb)
    private var balance: PcmStereoBalance? = if (owner.format.channels == 2) PcmStereoBalance(owner.format, options.balance) else null
    private var meter: PcmLevelMeter? = PcmLevelMeter(owner.format)
    private var head = 0
    private var queued = 0
    private var accepted = 0L
    internal var renderedFrames = 0L
        private set
    internal var lastConsumed = 0
        private set
    private var submittedFrames = 0L
    private var paused = options.paused
    private var muted = options.muted
    private var ending = false
    private var closed = false
    private var failure: AudioException? = null
    private val writers = Mutex()
    internal val terminal = CompletableDeferred<AudioException>()
    private val mutableState = MutableStateFlow<AudioMixerChannelState>(if (paused) AudioMixerChannelState.Paused else AudioMixerChannelState.Active)
    public val state: StateFlow<AudioMixerChannelState> = mutableState.asStateFlow()
    internal val canRender: Boolean get() = !closed && !paused && !checkNotNull(converter).finished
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
    public suspend fun finish() { writers.withLock { synchronized(owner.lock) { alive(); ending = true; updateState(); owner.pulse.signal() } } }
    /** Waits for the accepted source prefix to reach the OS render callback. Resampling needs
     * future input for its lookahead, or finish() to flush the last frames. Does not wait for speakers.
     */
    public suspend fun drain() {
        val target = synchronized(owner.lock) { alive(); convertedFrameCount(accepted, format.sampleRate, owner.format.sampleRate) }
        if (target == 0L) return
        while (true) {
            val previous = owner.pulse.value
            if (synchronized(owner.lock) { alive(); submittedFrames >= target }) break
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
    public fun stats(): AudioMixerChannelStats = synchronized(owner.lock) { alive(); AudioMixerChannelStats(accepted, queued, renderedFrames, submittedFrames, paused, muted) }
    public fun levels(resetAfterRead: Boolean = false): PcmLevels = synchronized(owner.lock) { alive(); checkNotNull(meter).levels(resetAfterRead) }
    internal fun render(): Int {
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
        renderedFrames = converter.outputFramesProduced
        checkNotNull(gain).process(samples, frames = frames); balance?.process(samples, frames = frames)
        if (muted) samples.fill(0f, 0, frames * owner.format.channels)
        checkNotNull(meter).process(samples, frames = frames)
        lastConsumed = consumed
        return frames
    }
    internal fun submitted(position: Long) {
        if (closed) return
        val changed = submittedFrames != position
        submittedFrames = position
        if (updateState() || changed) owner.pulse.signal()
    }
    private fun updateState(): Boolean {
        val next = when {
            ending && converter?.finished == true && submittedFrames == renderedFrames -> AudioMixerChannelState.Finished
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
        queue = null; converter = null; buffer = null; gain = null; balance = null; meter = null; queued = 0
        lease.release(); owner.retire(this); terminal.complete(closed())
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
