package com.mcal.media

import com.mcal.audio.*
import com.mcal.io.RandomAccessSource
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

/** Draft common tests for the internal A/V injection seam. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class MediaVideoAudioSyncTest {
    private class Input : RandomAccessSource {
        private val lock = SynchronizedObject()
        private var closeCount = 0
        val closes: Int get() = synchronized(lock) { closeCount }
        override suspend fun size() = 1L
        override suspend fun readAt(position: Long, destination: ByteArray, offset: Int, length: Int) = -1
        override suspend fun close() { synchronized(lock) { closeCount++ } }
    }

    private class Fixture(private val audioFrames: Long = 48_000L, val finalFrameAtEof: Boolean = false, val failVideoClose: Boolean = false, val audioStart: Long = 0L) : MediaFactory {
        override val bufferBytes = 0
        private val lock = SynchronizedObject()
        private val audioDriverList = mutableListOf<AudioDecoder>()
        private val videoDriverList = mutableListOf<VideoDecoder>()
        private val outputList = mutableListOf<Output>()
        private var audioActive = 0
        private var videoActive = 0
        val audioDrivers: List<AudioDecoder> get() = synchronized(lock) { audioDriverList.toList() }
        val videoDrivers: List<VideoDecoder> get() = synchronized(lock) { videoDriverList.toList() }
        val outputs: List<Output> get() = synchronized(lock) { outputList.toList() }
        val activeAudio: Int get() = synchronized(lock) { audioActive }
        val activeVideo: Int get() = synchronized(lock) { videoActive }
        fun addAudio(driver: AudioDecoder) = synchronized(lock) { audioDriverList += driver; audioActive++ }
        fun addVideo(driver: VideoDecoder) = synchronized(lock) { videoDriverList += driver; videoActive++ }
        fun addOutput(output: Output) = synchronized(lock) { outputList += output }
        fun closeAudio() = synchronized(lock) { audioActive-- }
        fun closeVideo() = synchronized(lock) { videoActive-- }
        val audio = FakeAudio(this)

        override suspend fun openAudio(source: RandomAccessSource, options: MediaDecodeOptions): MediaDecoderDriver {
            return AudioDecoder(this, audioFrames).also { addAudio(it) }
        }
        override suspend fun openVideo(source: RandomAccessSource, options: MediaVideoDecodeOptions): MediaVideoDecoderDriver {
            return VideoDecoder(this).also { addVideo(it) }
        }
        override suspend fun closeAndJoin() { assertEquals(0, activeAudio); assertEquals(0, activeVideo) }
    }

    private class AudioDecoder(private val fixture: Fixture, private val total: Long) : MediaDecoderDriver {
        override val info = MediaAudioInfo(1u, PcmFormat(48_000, 1), "test", "pcm", "positioned:1", total, total * 1_000_000_000L / 48_000, fixture.audioStart, 1)
        private val lock = SynchronizedObject()
        private var position = fixture.audioStart
        val cursor: Long get() = synchronized(lock) { position }
        private var closed = false
        override fun stop() = Unit
        override suspend fun read(destination: FloatArray, offsetFrames: Int, frames: Int): MediaAudioRead {
            check(!closed); currentCoroutineContext().ensureActive()
            val (count, first) = synchronized(lock) {
                val count = minOf(frames.toLong(), 256L, fixture.audioStart + total - position).toInt()
                val first = position
                position += count
                count to first
            }
            repeat(count) { destination[offsetFrames + it] = 0.1f }
            return MediaAudioRead(count, first, mediaFrameNanos(first, 48_000), synchronized(lock) { position == fixture.audioStart + total })
        }
        override suspend fun seek(frame: Long): Long = synchronized(lock) { position = frame.coerceIn(fixture.audioStart, fixture.audioStart + total); position }
        override suspend fun closeAndJoin() { if (!closed) { closed = true; fixture.closeAudio() } }
    }

    private class VideoDecoder(private val fixture: Fixture) : MediaVideoDecoderDriver {
        override val info = MediaVideoInfo(2u, 2, 2, "test", "test", 40_000_000, 0, 1, "test")
        private var index = 0
        private var closed = false
        private var closeFailureThrown = false
        override fun stop() = Unit
        override suspend fun seek(timestampNanos: Long): Long { index = (timestampNanos / 10_000_000).toInt().coerceIn(0, 4); return if (index == 4) timestampNanos else index * 10_000_000L }
        override suspend fun read(destination: ByteArray, offsetBytes: Int): MediaVideoRead {
            check(!closed); currentCoroutineContext().ensureActive()
            if (index >= 4) return MediaVideoRead(0, 40_000_000, 0, true)
            destination.fill(index.toByte(), offsetBytes, offsetBytes + 16)
            val current = index++
            return MediaVideoRead(16, current * 10_000_000L, 10_000_000, fixture.finalFrameAtEof && current == 3)
        }
        override suspend fun closeAndJoin() {
            if (!closed) { closed = true; fixture.closeVideo() }
            if (fixture.failVideoClose && !closeFailureThrown) {
                closeFailureThrown = true
                throw MediaException(MediaFailure.Unsupported, "test video disposal failure")
            }
        }
    }

    private class FakeAudio(private val fixture: Fixture) : MediaPlayerAudio {
        override suspend fun activate() = true
        override suspend fun open(format: PcmFormat, options: MediaAudioPlayerOptions): MediaPlayerOutput =
            Output().also { fixture.addOutput(it) }
        override suspend fun closeAndJoin() { assertTrue(fixture.outputs.all { it.closed }) }
    }

    /** accepted input and OS-consumed input are deliberately independent. */
    private class Output : MediaPlayerOutput {
        private val lock = SynchronizedObject()
        private val mutableState = MutableStateFlow<AudioStreamState>(AudioStreamState.Running)
        override val state = mutableState.asStateFlow()
        private val pulse = MutableStateFlow(0)
        private var acceptedCount = 0L
        private var processedCount = 0L
        private var audibleAt: Long? = null
        val firstAudible: Long? get() = synchronized(lock) { audibleAt }
        private var isPaused = true
        private var isEnded = false
        private var isClosed = false
        val accepted: Long get() = synchronized(lock) { acceptedCount }
        val processed: Long get() = synchronized(lock) { processedCount }
        val paused: Boolean get() = synchronized(lock) { isPaused }
        val ended: Boolean get() = synchronized(lock) { isEnded }
        val closed: Boolean get() = synchronized(lock) { isClosed }

        override suspend fun write(pcm: FloatArray, offset: Int, frames: Int): Int {
            val count = minOf(frames, 256)
            while (true) {
                currentCoroutineContext().ensureActive()
                val before = pulse.value
                val written = synchronized(lock) {
                    check(!isClosed)
                    val available = (2_048 - (acceptedCount - processedCount)).coerceAtLeast(0).toInt()
                    minOf(count, available).also { n ->
                        if (audibleAt == null) for (i in 0 until n) if (pcm[offset + i] != 0f) {
                            audibleAt = acceptedCount + i; break
                        }
                        acceptedCount += n
                    }
                }
                if (written > 0) { pulse.update { it + 1 }; return written }
                pulse.first { it != before }
            }
        }
        fun consume(frames: Long) {
            synchronized(lock) { processedCount = maxOf(processedCount, minOf(frames, acceptedCount)) }
            pulse.update { it + 1 }
        }
        fun fail(error: AudioException) { mutableState.value = AudioStreamState.Failed(error); pulse.update { it + 1 } }
        override suspend fun finish() { synchronized(lock) { check(!isClosed); isEnded = true }; pulse.update { it + 1 } }
        override suspend fun drain() {
            while (true) {
                currentCoroutineContext().ensureActive()
                val before = pulse.value
                if (synchronized(lock) { processedCount == acceptedCount }) return
                pulse.first { it != before }
            }
        }
        override suspend fun playback(): AudioPlaybackPosition = synchronized(lock) {
            check(!isClosed)
            AudioPlaybackPosition(processedCount, mediaFrameNanos(processedCount, 48_000), processedCount, processedCount,
                acceptedCount - processedCount, acceptedCount - processedCount, 0, 0, isEnded && processedCount == acceptedCount)
        }
        override fun setPaused(value: Boolean) { synchronized(lock) { check(!isClosed); isPaused = value }; pulse.update { it + 1 } }
        override suspend fun closeAndJoin() { synchronized(lock) { if (!isClosed) { isClosed = true; mutableState.value = AudioStreamState.Closed } }; pulse.update { it + 1 } }
    }

    private val videoOptions = MediaVideoPlayerOptions(
        video = MediaVideoDecodeOptions(maximumWidth = 2, maximumHeight = 2, maximumPacketBytes = 16, maximumBufferedFrames = 1),
        audio = MediaAudioPlayerOptions(source = AudioMixerChannelOptions(queueFrames = 2_048, paused = true), decodeBufferFrames = 256),
        initiallyPaused = true,
    )

    private suspend fun awaitFrame(player: MediaVideoPlayer, index: Int, generation: Long? = null): MediaVideoFrame =
        withTimeout(3_000) { player.frame.first { it != null && it.copyPixels()[0].toInt() == index && (generation == null || it.generation == generation) }!! }

    @Test fun consumedAudioMasterControlsVideoAndPauseSeekCreateNewEpochs() = runTest { withContext(Dispatchers.Default) {
        val fixture = Fixture(); val input = Input()
        val root = MediaRuntime(fixture, MediaRuntimeOptions(maximumPlayers = 2))
        try {
            val player = openMediaVideoPlayer(root, input, videoOptions, true) { fixture.audio }
            val first = awaitFrame(player, 0)
            player.play()
            withTimeout(3_000) { while (fixture.outputs.first().accepted < 1_024) delay(5) }
            val output = fixture.outputs.first()
            assertTrue(output.accepted > 0)
            assertEquals(0L, output.processed)
            delay(40)
            assertEquals(0, player.frame.value!!.copyPixels()[0].toInt(), "queued but unconsumed audio must not advance video")

            output.consume(480)
            awaitFrame(player, 1, first.generation)
            player.pause()
            val pausedAt = player.frame.value!!.timestampNanos
            output.consume(4_800)
            delay(40)
            assertEquals(pausedAt, player.frame.value!!.timestampNanos, "paused video must remain still")

            player.seek(20_000_000)
            val sought = awaitFrame(player, 2, first.generation + 1)
            assertEquals(20_000_000L, sought.timestampNanos)
            assertTrue(fixture.outputs.last().paused, "paused seek must leave replacement audio paused")
            assertEquals(960L, fixture.audioDrivers.last().cursor, "audio seek must use the matching 48kHz source frame")
            player.play()
            assertFalse(fixture.outputs.last().paused)
            player.closeAndJoin()
            assertEquals(1, input.closes)
            assertEquals(0, fixture.activeAudio); assertEquals(0, fixture.activeVideo)
            assertTrue(fixture.outputs.all { it.closed })
        } finally { root.closeAndJoin() }
    } }

    @Test fun lateAudioPreservesOpeningAndSeekTime() = runTest { withContext(Dispatchers.Default) {
        val fixture = Fixture(audioStart = 9_600)
        val root = MediaRuntime(fixture, MediaRuntimeOptions(maximumPlayers = 2))
        try {
            val player = openMediaVideoPlayer(root, Input(), videoOptions, true) { fixture.audio }
            val first = awaitFrame(player, 0)
            player.play()
            val output = fixture.outputs.first()
            withTimeout(3_000) { while (output.accepted < 1024) delay(5) }
            assertNull(output.firstAudible)
            assertEquals(0L, player.positionNanos())
            output.consume(480)
            awaitFrame(player, 1, first.generation)
            assertEquals(10_000_000L, player.positionNanos())
            player.pause()
            player.seek(20_000_000L)
            assertEquals(20_000_000L, player.positionNanos())
            player.play()
            val replacement = fixture.outputs.last()
            withTimeout(3_000) {
                while (replacement.firstAudible == null) {
                    replacement.consume(replacement.accepted)
                    delay(5)
                }
            }
            assertEquals(8_640L, replacement.firstAudible)
            player.pause()
            player.seek(210_000_000L)
            assertEquals(210_000_000L, player.positionNanos())
            player.play()
            val afterStart = fixture.outputs.last()
            withTimeout(3_000) { while (afterStart.firstAudible == null) delay(5) }
            assertEquals(0L, afterStart.firstAudible)
        } finally { root.closeAndJoin() }
    } }

    @Test fun shorterAudioCompletionLetsVideoClockContinueAndCloseJoinsResources() = runTest { withContext(Dispatchers.Default) {
        val fixture = Fixture(audioFrames = 480)
        val input = Input()
        val root = MediaRuntime(fixture, MediaRuntimeOptions(maximumPlayers = 2))
        try {
            val player = openMediaVideoPlayer(root, input, videoOptions, true) { fixture.audio }
            val first = awaitFrame(player, 0)
            player.play()
            // Consume a short 10ms audio track; the remaining video runs on the monotonic clock.
            val output = fixture.outputs.first()
            withTimeout(3_000) { while (output.accepted < 480 || !output.ended) delay(5) }
            output.consume(480)
            val end = withTimeout(3_000) { player.state.first { it == MediaVideoPlayerState.Ended } }
            assertEquals(MediaVideoPlayerState.Ended, end)
            assertTrue(player.positionNanos() >= 40_000_000, "video clock must reach the final frame end")
            assertEquals(first.generation, player.frame.value!!.generation)
            player.closeAndJoin()
            player.closeAndJoin()
            assertEquals(1, input.closes)
            assertTrue(fixture.outputs.all { it.closed })
            assertEquals(0, fixture.activeAudio); assertEquals(0, fixture.activeVideo)
            assertEquals(0, root.playerCount); assertEquals(0, root.decoderCount)
        } finally { root.closeAndJoin() }
    } }

    @Test fun finalNonEmptyEofReadPublishesItsPixels() = runTest { withContext(Dispatchers.Default) {
        val fixture = Fixture(audioFrames = 0, finalFrameAtEof = true)
        val root = MediaRuntime(fixture, MediaRuntimeOptions(maximumPlayers = 1))
        try {
            val player = openMediaVideoPlayer(root, Input(), videoOptions.copy(audioMode = MediaVideoAudio.Disabled), true) { fixture.audio }
            player.play()
            val last = awaitFrame(player, 3)
            assertEquals(30_000_000L, last.timestampNanos)
            assertEquals(3, last.copyPixels()[0].toInt())
            player.closeAndJoin()
        } finally { root.closeAndJoin() }
    } }

    @Test fun pausedOutputFailureFailsAndClosesPlayerResources() = runTest { withContext(Dispatchers.Default) {
        val fixture = Fixture()
        val input = Input()
        val root = MediaRuntime(fixture, MediaRuntimeOptions(maximumPlayers = 1))
        try {
            val player = openMediaVideoPlayer(root, input, videoOptions, true) { fixture.audio }
            val error = AudioException(AudioFailure.DeviceLost, "test output loss")
            fixture.outputs.first().fail(error)
            val failed = withTimeout(3_000) { player.state.first { it is MediaVideoPlayerState.Failed } } as MediaVideoPlayerState.Failed
            assertSame(error, failed.error)
            withTimeout(3_000) { while (root.playerCount != 0) delay(5) }
            assertEquals(1, input.closes)
            assertTrue(fixture.outputs.all { it.closed })
            assertEquals(0, fixture.activeAudio); assertEquals(0, fixture.activeVideo)
        } finally { root.closeAndJoin() }
    } }

    @Test fun videoDecoderDisposalFailureBecomesTypedPlayerFailure() = runTest { withContext(Dispatchers.Default) {
        val fixture = Fixture(audioFrames = 0, failVideoClose = true)
        val root = MediaRuntime(fixture, MediaRuntimeOptions(maximumPlayers = 1))
        try {
            val player = openMediaVideoPlayer(root, Input(), videoOptions.copy(audioMode = MediaVideoAudio.Disabled), true) { fixture.audio }
            player.play()
            val failed = withTimeout(3_000) { player.state.first { it is MediaVideoPlayerState.Failed } } as MediaVideoPlayerState.Failed
            assertIs<MediaException>(failed.error)
            assertEquals(MediaFailure.Unsupported, (failed.error as MediaException).kind)
            withTimeout(3_000) { while (root.playerCount != 0) delay(5) }
        } finally { root.closeAndJoin() }
    } }
}
