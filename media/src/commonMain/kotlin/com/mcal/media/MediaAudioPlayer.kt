package com.mcal.media

import com.mcal.audio.*
import com.mcal.io.RandomAccessSource
import com.mcal.runtime.AsyncCloseable
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.EmptyCoroutineContext

public data class MediaAudioPlayerOptions(
    public val output: AudioMixerOptions = AudioMixerOptions(),
    /** Initial source controls. Pause affects the next mixer block, not frames already at the OS. */
    public val source: AudioMixerChannelOptions = AudioMixerChannelOptions(paused = true),
    public val decodeBufferFrames: Int = 1024,
    public val maximumTimelineSegments: Int = 128,
    /** Used only when openAudioPlayer creates its own AudioRuntime. Audio has its own budgets. */
    public val audioRuntime: AudioRuntimeOptions = AudioRuntimeOptions(maximumStreams = 1),
) {
    init { require(decodeBufferFrames in 1..65536 && maximumTimelineSegments in 1..4096) }
    internal fun snapshot() = copy(output = output.copy(effects = output.effects.toList()), source = source.copy(effects = source.effects.toList()))
    internal fun bufferBytes(decode: MediaDecodeOptions): Int = decodeBufferFrames * decode.maximumChannels * 4 + maximumTimelineSegments * 24
}
public sealed interface MediaPlayerState {
    public data object Paused : MediaPlayerState
    public data object Playing : MediaPlayerState
    public data class Seeking(public val requestedFrame: Long, public val playWhenReady: Boolean) : MediaPlayerState
    public data object Ended : MediaPlayerState
    public data object Closed : MediaPlayerState
    public data class Failed(public val error: Throwable) : MediaPlayerState
}
/** Source timeline mapped from the OS render callback. Counts exclude timestamp gaps;
 * pendingFrames includes decoded PCM not yet consumed. Deliberate effect delays and physical
 * speaker latency are not compensated. Complete includes this player's master effect tail.
 */
public data class MediaPlaybackPosition(
    public val generation: Long, public val sourceFrame: Long, public val timestampNanos: Long,
    public val decodedFrames: Long, public val pendingFrames: Long,
    public val convertedFrames: Long, public val outputFrames: Long,
    public val deviceLatencyNanos: Long, public val clockNanos: Long, public val complete: Boolean,
)

internal suspend fun openMediaAudioPlayer(runtime: MediaRuntime, source: RandomAccessSource, options: MediaAudioPlayerOptions,
    decode: MediaDecodeOptions, closeSource: Boolean, countAsPlayer: Boolean = true, preserveLeadingSilence: Boolean = false, audioFactory: suspend () -> MediaPlayerAudio): MediaAudioPlayer {
    rejectMediaReentry(runtime)
    val input = MediaSourceOwner(runtime, source, closeSource)
    var player: MediaAudioPlayer? = null
    try {
        val frozen = options.snapshot(); val parent = currentCoroutineContext()[MediaCall]
        val created = runtime.createPlayer(frozen.bufferBytes(decode), countAsPlayer) { lease -> MediaAudioPlayer(runtime, source, input, lease, frozen, decode, preserveLeadingSilence, audioFactory, parent) }
        player = created; created.initialize(); currentCoroutineContext().ensureActive(); runtime.alive(); return created
    } catch (error: Throwable) {
        withContext(NonCancellable) {
            try { if (player != null) player.closeAndJoin() else input.close() }
            catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
        }
        if (error is CancellationException) { currentCoroutineContext().ensureActive(); if (runtime.isClosing) throw mediaClosed() }
        throw error
    }
}

/** Owns a dedicated mixer/output so seeking can discard old queued audio and reset effects.
 * The stable input stays open across epochs; decoder instances borrow it. EOF releases the
 * decoder at EOF, retaining the output so queued OS audio is not cut off. play() can reopen
 * for replay. Close joins every epoch and source callback.
 */
public class MediaAudioPlayer internal constructor(
    private val runtime: MediaRuntime, sourceArgument: RandomAccessSource, private val input: MediaSourceOwner,
    private val lease: MediaLease, private val options: MediaAudioPlayerOptions, private val decode: MediaDecodeOptions,
    private val preserveLeadingSilence: Boolean, audioFactory: suspend () -> MediaPlayerAudio, parent: MediaCall?,
) : AsyncCloseable {
    private var sourceRef: RandomAccessSource? = sourceArgument
    private var factory: (suspend () -> MediaPlayerAudio)? = audioFactory
    private var audio: MediaPlayerAudio? = null
    private var metadata: MediaAudioInfo? = null
    public val info: MediaAudioInfo get() = synchronized(runtime.lock) { checkNotNull(metadata) }
    private val scope = CoroutineScope(runtime.scope.coroutineContext + SupervisorJob(runtime.scope.coroutineContext[Job]))
    private val controls = Mutex()
    private val tasks = mutableListOf<Deferred<*>>()
    private var completion: CompletableDeferred<Unit>? = null
    private var failure: Throwable? = null
    private val playing = MutableStateFlow(!options.source.paused)
    private val mutableState = MutableStateFlow<MediaPlayerState>(if (playing.value) MediaPlayerState.Playing else MediaPlayerState.Paused)
    public val state: StateFlow<MediaPlayerState> = mutableState.asStateFlow()
    private val mutableOutput = MutableStateFlow<AudioStreamState>(AudioStreamState.Suspended)
    public val outputState: StateFlow<AudioStreamState> = mutableOutput.asStateFlow()
    private var current: Epoch? = null
    private var generation = 0L
    private var last = MediaPlaybackPosition(0,0,0,0,0,0,0,0,0,false)
    private val startup = scope.async(context = parent ?: EmptyCoroutineContext, start = CoroutineStart.LAZY) {
        val create = checkNotNull(factory)
        val opened = mediaCall(runtime) { create() }
        synchronized(runtime.lock) { audio = opened; factory = null }
        createEpoch(null)
    }
    internal suspend fun initialize() { startup.start(); startup.await() }
    private fun alive() { failure?.let { throw it }; if (completion != null || runtime.isClosing || !scope.isActive) throw mediaClosed() }
    /** Call from a browser user action when outputState is Suspended. No control queue precedes activation. */
    public suspend fun activate(): Boolean {
        rejectMediaReentry(runtime)
        val parent = currentCoroutineContext()[MediaCall]
        val task = synchronized(runtime.lock) {
            alive(); if (tasks.size >= 16) throw MediaException(MediaFailure.Limit,"Too many player operations")
            val selected = checkNotNull(audio)
            // Undispatched execution preserves the browser's transient user activation.
            scope.async(start = CoroutineStart.UNDISPATCHED) { mediaCall(runtime,parent) { selected.activate() } }.also { tasks += it }
        }
        try { return task.await() }
        catch (error: Throwable) {
            withContext(NonCancellable) { task.cancel(); task.join() }
            if (error is CancellationException) { currentCoroutineContext().ensureActive(); if (completion != null || runtime.isClosing) throw mediaClosed() }
            throw error
        }
        finally { synchronized(runtime.lock) { tasks.removeAll { it === task } } }
    }
    public suspend fun play() { activate(); setPaused(false) }
    public suspend fun pause() { setPaused(true) }
    public suspend fun setPaused(value: Boolean) { setPaused(value, replayEnded = true) }
    // A video's silent tail resumes its clock without replaying an already consumed track.
    internal suspend fun setPaused(value: Boolean, replayEnded: Boolean) { command {
        if (!value && synchronized(runtime.lock) { mutableState.value == MediaPlayerState.Ended }) {
            if (!replayEnded) return@command
            playing.value = true; replaceEpoch(info.firstFrame); return@command
        }
        val epoch = synchronized(runtime.lock) {
            alive(); playing.value = !value
            if (mutableState.value != MediaPlayerState.Ended) mutableState.value = if (value) MediaPlayerState.Paused else MediaPlayerState.Playing
            current
        }
        try { epoch?.output?.setPaused(value) }
        catch (error: Throwable) { if (!synchronized(runtime.lock) { epoch?.settling == true || current !== epoch || completion != null }) throw error }
    } }
    /** Cancels and joins the old epoch before reopening the stable source and fresh output.
     * Preserves play/pause intent. The returned timeline frame can differ at container gaps.
     */
    public suspend fun seek(frame: Long): Long { require(frame >= 0); return command { replaceEpoch(frame) } }
    private suspend fun replaceEpoch(frame: Long): Long {
        val old = synchronized(runtime.lock) { alive(); mutableState.value = MediaPlayerState.Seeking(frame,playing.value); current.also { current = null } }
        old?.closeAndJoin()
        return createEpoch(frame)
    }
    private suspend fun createEpoch(frame: Long?): Long {
        var decoder: MediaAudioDecoder? = null; var output: MediaPlayerOutput? = null; var epoch: Epoch? = null
        try {
            decoder = runtime.openAudio(checkNotNull(sourceRef), decode, closeSource = false)
            val selected = decoder.info
            synchronized(runtime.lock) { alive(); if (metadata != null && metadata != selected) throw MediaException(MediaFailure.FormatChanged,"Stable media source changed between playback epochs") }
            val requested = frame ?: if (preserveLeadingSilence) 0L else selected.firstFrame
            val first = if (frame == null) selected.firstFrame
                else decoder.seek(if (preserveLeadingSilence) maxOf(requested, selected.firstFrame) else requested)
            val timelineStart = if (preserveLeadingSilence) minOf(requested, first) else first
            output = mediaCall(runtime) { checkNotNull(audio).open(selected.format, options) }
            currentCoroutineContext().ensureActive()
            val created = Epoch(decoder, output, timelineStart, first, synchronized(runtime.lock) { if (generation == Long.MAX_VALUE) throw MediaException(MediaFailure.Limit,"Too many playback epochs"); generation+1 })
            epoch = created
            synchronized(runtime.lock) {
                alive(); metadata = selected; generation = created.id; current = created
                last = MediaPlaybackPosition(generation,timelineStart,mediaFrameNanos(timelineStart,selected.format.sampleRate),0,0,0,0,0,0,false)
                mutableState.value = if (playing.value) MediaPlayerState.Playing else MediaPlayerState.Paused
            }
            created.output.setPaused(!playing.value); created.start()
            decoder = null; output = null; epoch = null; return first
        } finally {
            withContext(NonCancellable) {
                if (epoch != null) epoch.closeAndJoin()
                else { try { output?.closeAndJoin() } finally { decoder?.closeAndJoin() } }
            }
        }
    }
    /** Fresh query; it does not wait behind a source read, pause or seek control. During a
     * seek, the last completed position remains available until the new epoch is attached.
     */
    public suspend fun position(): MediaPlaybackPosition {
        rejectMediaReentry(runtime)
        val epoch = synchronized(runtime.lock) { alive(); current }
        if (epoch != null && !synchronized(runtime.lock) { epoch.ended }) {
            try {
                val raw = epoch.output.playback()
                synchronized(runtime.lock) { alive(); if (current === epoch && !epoch.settling && !epoch.ended) last = epoch.snapshot(raw,false) }
            } catch (cancel: CancellationException) { throw cancel
            } catch (error: Throwable) {
                synchronized(runtime.lock) { alive(); if (current === epoch && !epoch.settling && !epoch.ended) throw error }
            }
        }
        return synchronized(runtime.lock) { alive(); last }
    }
    private suspend fun <T> command(operation: suspend () -> T): T {
        rejectMediaReentry(runtime); val parent = currentCoroutineContext()[MediaCall]
        val task = synchronized(runtime.lock) {
            alive(); if (tasks.size >= 16) throw MediaException(MediaFailure.Limit,"Too many queued player controls")
            scope.async(context = parent ?: EmptyCoroutineContext, start = CoroutineStart.LAZY) { controls.withLock { synchronized(runtime.lock) { alive() }; operation() } }.also { tasks += it }
        }
        try { task.start(); return task.await() }
        catch (error: Throwable) {
            withContext(NonCancellable) {
                task.cancel(); task.join()
                synchronized(runtime.lock) { if (error !is CancellationException && completion == null && !runtime.isClosing) { failure = failure ?: error; mutableState.value = MediaPlayerState.Failed(checkNotNull(failure)) } }
                try { closeAndJoin() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
            }
            if (error is CancellationException) { currentCoroutineContext().ensureActive(); throw mediaClosed() }
            throw error
        } finally { synchronized(runtime.lock) { tasks.removeAll { it === task } } }
    }
    private inner class Epoch(val decoder: MediaAudioDecoder, val output: MediaPlayerOutput, private val first: Long, private val firstDecoded: Long, val id: Long) : AsyncCloseable {
        private var pcm: FloatArray? = FloatArray(options.decodeBufferFrames * decoder.info.format.channels)
        private var timeline: MediaPlayerTimeline? = MediaPlayerTimeline(options.maximumTimelineSegments, first)
        private var decoded = 0L
        var settling = false
        var ended = false
        private val disposal = Mutex()
        private var disposed = false
        private var closeFailure: Throwable? = null
        private val work = scope.launch(start = CoroutineStart.LAZY) {
            var error: Throwable? = null
            try {
                coroutineScope {
                    val observer = launch {
                        output.state.collect { value ->
                            synchronized(runtime.lock) { if (current === this@Epoch) mutableOutput.value = value }
                            when (value) {
                                is AudioStreamState.Failed -> throw value.error
                                AudioStreamState.Closed -> throw AudioException(AudioFailure.Closed,"Playback output closed")
                                else -> Unit
                            }
                        }
                    }
                    try {
                        val buffer = checkNotNull(pcm)
                        var silentAt = first
                        while (silentAt < firstDecoded) {
                            val frames = minOf(firstDecoded - silentAt, options.decodeBufferFrames.toLong()).toInt()
                            silentAt += write(buffer, 0, frames, silentAt)
                        }
                        while (true) {
                            playing.first { it }; currentCoroutineContext().ensureActive()
                            val read = decoder.read(buffer)
                            if (read.frames.toLong() > Long.MAX_VALUE-read.firstFrame) throw MediaException(MediaFailure.Limit,"Media timeline is too long")
                            synchronized(runtime.lock) { if (read.frames.toLong() > Long.MAX_VALUE-decoded) throw MediaException(MediaFailure.Limit,"Playback is too long"); decoded += read.frames }
                            var offset = 0
                            while (offset < read.frames) {
                                offset += write(buffer, offset, read.frames - offset, read.firstFrame + offset)
                            }
                            if (read.end) break
                        }
                        output.finish(); output.drain()
                        val raw = output.playback()
                        val finalPosition = synchronized(runtime.lock) {
                            if (!raw.complete || raw.sourceFrames != checkNotNull(timeline).accepted) throw MediaException(MediaFailure.Internal,"Playback drained before consuming its source")
                            snapshot(raw,true)
                        }
                        decoder.closeAndJoin()
                        synchronized(runtime.lock) {
                            ended = true; pcm = null; timeline = null
                            if (current === this@Epoch && completion == null && !runtime.isClosing) {
                                last = finalPosition; mutableState.value = MediaPlayerState.Ended
                            }
                        }
                        // OS callback completion precedes physical playback. Retain the output
                        // and its observer until replay/seek/close so the final buffer can play.
                        awaitCancellation()
                    } finally { observer.cancelAndJoin() }
                }
            } catch (cancel: CancellationException) { throw cancel }
            catch (cause: Throwable) { error = cause }
            finally {
                synchronized(runtime.lock) { settling = true }
                withContext(NonCancellable) {
                    try { dispose() } catch (close: Throwable) { if (error == null) error = close else if (error !== close) error!!.addSuppressed(close) }
                    synchronized(runtime.lock) {
                        if (current === this@Epoch && completion == null && !runtime.isClosing) {
                            current = null
                            if (error != null) { failure = failure ?: error; mutableState.value = MediaPlayerState.Failed(checkNotNull(failure)) }
                            else { failure = mediaClosed(); mutableState.value = MediaPlayerState.Failed(checkNotNull(failure)) }
                        }
                    }
                }
            }
        }
        private suspend fun write(buffer: FloatArray, offset: Int, frames: Int, first: Long): Int {
            playing.first { it }; currentCoroutineContext().ensureActive()
            while (!synchronized(runtime.lock) { checkNotNull(timeline).hasCapacity(first) }) {
                playing.first { it }
                val raw = output.playback()
                synchronized(runtime.lock) { if (current === this@Epoch) last = snapshot(raw,false) }
                delay(1)
            }
            val n = output.write(buffer, offset, frames)
            if (n !in 1..frames) throw MediaException(MediaFailure.Internal,"Invalid playback write count")
            synchronized(runtime.lock) { checkNotNull(timeline).record(first,n) }
            return n
        }
        fun start() { work.start() }
        fun snapshot(raw: AudioPlaybackPosition, complete: Boolean): MediaPlaybackPosition {
            val mapping = checkNotNull(timeline); val frame = mapping.observe(raw.sourceFrames)
            return MediaPlaybackPosition(id,frame,mediaFrameNanos(frame,decoder.info.format.sampleRate),decoded,
                decoded-(minOf(raw.sourceFrames,mapping.accepted)-(firstDecoded-first)).coerceAtLeast(0),raw.convertedFrames,raw.outputFrames,raw.deviceLatencyNanos,raw.clockNanos,complete)
        }
        private suspend fun dispose() = disposal.withLock {
            if (!disposed) {
                disposed = true; var error: Throwable? = null
                try { output.closeAndJoin() } catch (close: Throwable) { error = close }
                try { decoder.closeAndJoin() } catch (close: Throwable) { if (error == null) error = close else if (error !== close) error!!.addSuppressed(close) }
                synchronized(runtime.lock) { pcm = null; timeline = null }; closeFailure = error
            }
            closeFailure?.let { throw it }
        }
        override suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
            synchronized(runtime.lock) { settling = true }; work.cancel(); work.join(); dispose(); Unit
        }
    }
    override suspend fun closeAndJoin(): Unit {
        rejectMediaReentry(runtime)
        withContext(NonCancellable) {
            var first = false
            val done = synchronized(runtime.lock) { completion ?: CompletableDeferred<Unit>().also { completion = it; first = true } }
            if (first) {
                var error: Throwable? = null
                suspend fun release(block: suspend () -> Unit) { try { block() } catch (close: Throwable) { if (error == null) error = close else if (error !== close) error!!.addSuppressed(close) } }
                scope.cancel(); release { scope.coroutineContext[Job]?.join() }
                release { synchronized(runtime.lock) { current.also { current = null } }?.closeAndJoin() }
                release { audio?.closeAndJoin() }; release { input.close() }
                synchronized(runtime.lock) {
                    sourceRef = null; factory = null; audio = null; tasks.clear(); lease.release(); runtime.retire(this@MediaAudioPlayer)
                    mutableOutput.value = AudioStreamState.Closed
                    if (failure == null) mutableState.value = MediaPlayerState.Closed
                }
                error?.let { done.completeExceptionally(it) } ?: done.complete(Unit)
            }
            done.await()
        }
    }
}
