@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.mcal.media

import com.mcal.audio.*
import com.mcal.io.RandomAccessSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlin.test.*

class MediaAudioPlayerTest {
    private class Input : RandomAccessSource {
        var closed = 0
        override suspend fun size() = 4096L
        override suspend fun readAt(position: Long, destination: ByteArray, offset: Int, length: Int) = -1
        override suspend fun close() { closed++ }
    }
    private class Factory : MediaFactory {
        override val bufferBytes = 0
        val decoders = mutableListOf<Decoder>()
        var active = 0; var peak = 0; var closed = 0; var gaps = false
        var opening: (suspend () -> Unit)? = null
        override suspend fun openAudio(source: RandomAccessSource, options: MediaDecodeOptions): MediaDecoderDriver {
            opening?.invoke(); active++; peak = maxOf(peak,active)
            return Decoder(this,gaps).also { decoders += it }
        }
        override suspend fun closeAndJoin() { assertEquals(0,active); closed++ }
    }
    private class Decoder(private val factory: Factory, val gaps: Boolean) : MediaDecoderDriver {
        override val info = MediaAudioInfo(1u,PcmFormat(48000,1),"test","pcm","positioned:1",132,2750000,100,1)
        var closed = 0; var position = 0; var reads = 0
        var reading: (suspend () -> Unit)? = null
        override fun stop() = Unit
        override suspend fun read(destination: FloatArray, offsetFrames: Int, frames: Int): MediaAudioRead {
            check(closed == 0); reading?.invoke(); reads++
            val n = minOf(frames,2,32-position); val first = 100L+position+(if (gaps) position/2*10 else 0)
            repeat(n) { destination[offsetFrames+it] = (first+it).toFloat()/1024 }; position+=n
            return MediaAudioRead(n,first,mediaFrameNanos(first,48000),position == 32)
        }
        override suspend fun seek(frame: Long): Long { position = (frame-100).coerceIn(0,32).toInt(); return 100L+position }
        override suspend fun closeAndJoin() { assertEquals(0,closed); closed++; factory.active-- }
    }
    private class Audio : MediaPlayerAudio {
        val outputs = mutableListOf<Output>()
        var auto = true; var closed = 0
        var activating: (suspend () -> Unit)? = null
        override suspend fun activate(): Boolean { activating?.invoke(); return true }
        override suspend fun open(format: PcmFormat, options: MediaAudioPlayerOptions): MediaPlayerOutput = Output(auto).also { outputs += it }
        override suspend fun closeAndJoin() { assertTrue(outputs.all { it.closed == 1 }); closed++ }
    }
    private class Output(var auto: Boolean) : MediaPlayerOutput {
        private val mutable = MutableStateFlow<AudioStreamState>(AudioStreamState.Running)
        override val state = mutable.asStateFlow()
        private val pulse = MutableStateFlow(0)
        var paused = true; var accepted = 0L; var processed = 0L; var ended = false; var closed = 0
        val pcm = mutableListOf<Float>()
        var querying: (suspend () -> Unit)? = null
        private fun checkOpen() { check(closed == 0) }
        fun advance(frames: Long = accepted) { processed = maxOf(processed,minOf(frames,accepted)); pulse.update { it+1 } }
        fun fail(error: AudioException) { mutable.value = AudioStreamState.Failed(error); pulse.update { it+1 } }
        private fun process() { if (auto && !paused) advance() }
        override suspend fun write(pcm: FloatArray, offset: Int, frames: Int): Int {
            while (true) {
                checkOpen(); currentCoroutineContext().ensureActive(); process(); val before = pulse.value
                val count = minOf(frames,3,(8-(accepted-processed)).toInt())
                if (count > 0) { repeat(count) { this.pcm += pcm[offset+it] }; accepted+=count; process(); return count }
                pulse.first { it != before }
            }
        }
        override suspend fun finish() { checkOpen(); ended = true }
        override suspend fun drain() { while (true) { checkOpen(); process(); val before = pulse.value; if (processed == accepted) return; pulse.first { it != before } } }
        override suspend fun playback(): AudioPlaybackPosition {
            val hook = querying; querying = null; hook?.invoke()
            checkOpen(); process()
            return AudioPlaybackPosition(processed,mediaFrameNanos(processed,48000),processed,processed,accepted-processed,accepted-processed,7000,9000,ended && processed == accepted)
        }
        override fun setPaused(value: Boolean) { checkOpen(); paused = value; process(); pulse.update { it+1 } }
        override suspend fun closeAndJoin() { assertEquals(0,closed); closed++; mutable.value = AudioStreamState.Closed; pulse.update { it+1 } }
    }
    private fun TestScope.root(factory: Factory = Factory(), players: Int = 8) = MediaRuntime(factory,
        MediaRuntimeOptions(maximumDecoders=1,maximumPlayers=players),StandardTestDispatcher(testScheduler))
    private fun options(paused: Boolean = true, segments: Int = 8) = MediaAudioPlayerOptions(
        source=AudioMixerChannelOptions(queueFrames=8,paused=paused),decodeBufferFrames=4,maximumTimelineSegments=segments)
    private suspend fun player(root: MediaRuntime, source: Input, audio: Audio, options: MediaAudioPlayerOptions = options(), owned: Boolean = true) =
        openMediaAudioPlayer(root,source,options,MediaDecodeOptions(),owned){audio}

    @Test fun pausedPlayerReplaysAfterEofWithoutClosingItsStableSource() = runTest {
        val factory = Factory(); val root = root(factory); val input = Input(); val audio = Audio()
        try {
            val player = player(root,input,audio); runCurrent()
            assertEquals(0,factory.decoders.single().reads); assertEquals(MediaPlayerState.Paused,player.state.value)
            assertEquals(100L,player.position().sourceFrame); assertEquals(1,root.playerCount)
            player.play(); player.state.first { it == MediaPlayerState.Ended }
            val end = player.position(); assertEquals(132L,end.sourceFrame); assertEquals(32L,end.decodedFrames); assertEquals(0L,end.pendingFrames)
            assertTrue(end.complete); assertEquals(0,root.decoderCount); assertEquals(0,input.closed); assertEquals(0,audio.outputs.single().closed)
            player.play(); player.state.first { it == MediaPlayerState.Ended }; assertEquals(2L,player.position().generation)
            assertEquals(2,factory.decoders.size); assertEquals(1,factory.peak)
            player.closeAndJoin(); player.closeAndJoin(); assertEquals(1,input.closed); assertEquals(1,audio.closed); assertEquals(0,root.playerCount)
        } finally { root.closeAndJoin() }
    }
    @Test fun decodeIsBoundedByOutputCapacityAndPauseReturnsWhileFull() = runTest {
        val factory = Factory(); val root = root(factory); val input = Input(); val audio = Audio().apply { auto=false }
        try {
            val player = player(root,input,audio,options(paused=false)); runCurrent()
            val output = audio.outputs.single(); assertEquals(8L,output.accepted); assertTrue(factory.decoders.single().position <= 12)
            val position = player.position(); assertEquals(100L,position.sourceFrame); assertTrue(position.pendingFrames <= 12); assertFalse(position.complete)
            player.pause(); val count = factory.decoders.single().reads; runCurrent(); assertEquals(count,factory.decoders.single().reads)
            assertTrue(output.paused); assertEquals(MediaPlayerState.Paused,player.state.value)
            output.auto=true; player.play(); player.state.first { it == MediaPlayerState.Ended }
        } finally { root.closeAndJoin() }
    }
    @Test fun seekDropsOldOutputAndNeverNeedsTwoDecoderLeases() = runTest {
        val factory = Factory(); val root = root(factory); val audio = Audio().apply { auto=false }; val input = Input()
        try {
            val player = player(root,input,audio,options(paused=false)); runCurrent(); val old = audio.outputs.single()
            assertEquals(120L,player.seek(120)); runCurrent()
            assertEquals(1,old.closed); assertEquals(1,factory.decoders.first().closed); assertEquals(1,factory.peak)
            assertEquals(2,audio.outputs.size); assertEquals(120L,player.position().sourceFrame); assertEquals(2L,player.position().generation)
            assertTrue(audio.outputs.last().pcm.all { it >= 120f/1024 }); assertEquals(0,input.closed)
            player.pause(); assertEquals(123L,player.seek(123)); runCurrent()
            assertEquals(MediaPlayerState.Paused,player.state.value); assertEquals(0L,audio.outputs.last().accepted)
            assertFailsWith<IllegalArgumentException>{player.seek(-1)}; assertEquals(123L,player.position().sourceFrame)
        } finally { root.closeAndJoin() }
    }
    @Test fun timelineHasBoundedBackpressureAndPreservesSourceGaps() = runTest {
        val factory = Factory().apply { gaps=true }; val root = root(factory); val audio = Audio().apply { auto=false }
        try {
            val player = player(root,Input(),audio,options(paused=false,segments=1)); runCurrent(); val output = audio.outputs.single()
            assertEquals(2L,output.accepted); assertEquals(100L,player.position().sourceFrame)
            output.advance(); assertEquals(102L,player.position().sourceFrame); advanceTimeBy(1); runCurrent()
            assertEquals(4L,output.accepted); output.advance(3); assertEquals(113L,player.position().sourceFrame)
            output.auto=true; advanceUntilIdle(); assertEquals(MediaPlayerState.Ended,player.state.value)
            assertEquals(282L,player.position().sourceFrame); assertEquals(32L,player.position().decodedFrames)
        } finally { root.closeAndJoin() }
    }
    @Test fun parentCloseWaitsForCancelledReadFinalizerAndThenClosesInput() = runTest {
        val factory = Factory(); val root = root(factory); val input = Input(); val audio = Audio(); val player = player(root,input,audio)
        val entered = CompletableDeferred<Unit>(); val finishing = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        factory.decoders.single().reading = {
            try { entered.complete(Unit); awaitCancellation() } finally { withContext(NonCancellable) { finishing.complete(Unit); release.await() } }
        }
        player.play(); entered.await(); val close = async { root.closeAndJoin() }; finishing.await(); runCurrent()
        assertFalse(close.isCompleted); assertEquals(0,input.closed); release.complete(Unit); close.await()
        assertEquals(1,input.closed); assertEquals(1,audio.closed); assertEquals(0,root.playerCount); assertEquals(0,root.decoderCount); assertEquals(0,root.bufferBytesReserved)
        assertEquals(MediaPlayerState.Closed,player.state.value)
    }
    @Test fun outputLossCancelsPendingSourceAndKeepsTheOriginalFailure() = runTest {
        val factory = Factory(); val root = root(factory); val input = Input(); val audio = Audio()
        try {
            val player = player(root,input,audio); val entered = CompletableDeferred<Unit>(); val stopped = CompletableDeferred<Unit>()
            factory.decoders.single().reading = { try { entered.complete(Unit); awaitCancellation() } finally { stopped.complete(Unit) } }
            player.play(); entered.await(); val error = AudioException(AudioFailure.DeviceLost,"device gone"); audio.outputs.single().fail(error)
            player.state.first { it is MediaPlayerState.Failed }; stopped.await()
            assertSame(error,(player.state.value as MediaPlayerState.Failed).error); assertEquals(1,audio.outputs.single().closed); assertEquals(0,root.decoderCount)
            player.closeAndJoin(); assertEquals(1,input.closed)
        } finally { root.closeAndJoin() }
    }
    @Test fun cancelledSeekClosesEveryPartialEpochAndThePlayer() = runTest {
        val factory = Factory(); val root = root(factory); val input = Input(); val audio = Audio(); val player = player(root,input,audio)
        val entered = CompletableDeferred<Unit>(); factory.opening = { entered.complete(Unit); awaitCancellation() }
        val seeking = launch { player.seek(120) }; entered.await(); seeking.cancelAndJoin()
        assertEquals(MediaPlayerState.Closed,player.state.value); assertEquals(1,input.closed); assertEquals(1,audio.closed)
        assertEquals(0,root.playerCount); assertEquals(0,root.decoderCount); root.closeAndJoin()
    }
    @Test fun rootOwnsPendingOpensAndRejectsPlayerQuotaWithoutLeakingSources() = runTest {
        val factory = Factory(); val root = root(factory,players=1); val input = Input(); val audio = Audio()
        val entered = CompletableDeferred<Unit>(); factory.opening = { entered.complete(Unit); awaitCancellation() }
        val opening = async { runCatching { player(root,input,audio) } }; entered.await()
        val rejected = Input(); assertEquals(MediaFailure.Limit,assertFailsWith<MediaException>{player(root,rejected,Audio())}.kind); assertEquals(1,rejected.closed)
        root.closeAndJoin(); assertEquals(MediaFailure.Closed,(opening.await().exceptionOrNull() as MediaException).kind)
        assertEquals(1,input.closed); assertEquals(1,audio.closed); assertEquals(0,root.playerCount)
    }
    @Test fun activationRunsImmediatelyButRootCloseStillJoinsIt() = runTest {
        val root = root(); val input = Input(); val audio = Audio(); val player = player(root,input,audio)
        val entered = CompletableDeferred<Unit>(); val finalizing = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        audio.activating = {
            try { entered.complete(Unit); awaitCancellation() } finally { withContext(NonCancellable) { finalizing.complete(Unit); release.await() } }
        }
        val activating = async(start=CoroutineStart.UNDISPATCHED){runCatching{player.activate()}}
        assertTrue(entered.isCompleted)
        val closing = async { root.closeAndJoin() }; finalizing.await(); runCurrent(); assertFalse(closing.isCompleted); assertEquals(0,input.closed)
        release.complete(Unit); closing.await(); assertEquals(MediaFailure.Closed,(activating.await().exceptionOrNull() as MediaException).kind)
        assertEquals(1,input.closed); assertEquals(1,audio.closed)
    }
    @Test fun borrowedInputAndSourceReentryRemainControlled() = runTest {
        val factory = Factory(); val root = root(factory); val input = Input(); val audio = Audio()
        try {
            val player = player(root,input,audio,owned=false)
            factory.decoders.single().reading = { assertEquals(MediaFailure.Busy,assertFailsWith<MediaException>{player.pause()}.kind) }
            player.play(); player.state.first { it == MediaPlayerState.Ended }; player.closeAndJoin(); assertEquals(0,input.closed)
        } finally { root.closeAndJoin() }
    }
    @Test fun timelinePrecisionAndOverflowAreExplicit() {
        val mapping = MediaPlayerTimeline(2,9007199254740993L)
        mapping.record(9007199254740993L,3); assertEquals(9007199254740995L,mapping.observe(2))
        mapping.record(9007199254741000L,2); assertEquals(9007199254740996L,mapping.observe(3))
        assertEquals(9007199254741001L,mapping.observe(4)); assertEquals(9007199254741001L,mapping.observe(0))
        assertEquals(9007199254741002L,mapping.observe(Long.MAX_VALUE)); assertTrue(mapping.hasCapacity(1))
        assertFailsWith<IllegalStateException>{mapping.record(Long.MAX_VALUE,1)}
        assertEquals(Long.MAX_VALUE,mediaFrameNanos(Long.MAX_VALUE,8000))
    }
    @Test fun positionQueryRacingEofReturnsTheFinalSnapshot() = runTest {
        val root = root(); val audio = Audio()
        try {
            val player = player(root,Input(),audio); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            audio.outputs.single().querying = { entered.complete(Unit); release.await() }
            val query = async { player.position() }; entered.await(); player.play(); player.state.first { it == MediaPlayerState.Ended }
            release.complete(Unit); val position = query.await(); assertEquals(132L,position.sourceFrame); assertTrue(position.complete)
            assertEquals(0,audio.outputs.single().closed)
        } finally { root.closeAndJoin() }
    }
}
