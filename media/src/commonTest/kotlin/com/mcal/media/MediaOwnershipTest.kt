@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.mcal.media

import com.mcal.audio.PcmFormat
import com.mcal.io.RandomAccessSource
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

class MediaOwnershipTest {
    private class Input : RandomAccessSource {
        var closed = 0
        var closing: (suspend () -> Unit)? = null
        override suspend fun size() = 4096L
        override suspend fun readAt(position: Long, destination: ByteArray, offset: Int, length: Int) = -1
        override suspend fun close() { closed++; closing?.invoke() }
    }
    private class Decoder : MediaDecoderDriver {
        override val info = MediaAudioInfo(1u, PcmFormat(48000, 1), "test", "pcm", "positioned:1", 16, 333333, 0, 1)
        var closed = 0; var stopped = 0
        var reading: (suspend () -> Unit)? = null
        var position = 0L
        override fun stop() { stopped++ }
        override suspend fun read(destination: FloatArray, offsetFrames: Int, frames: Int): MediaAudioRead {
            reading?.invoke()
            val n = minOf(frames.toLong(), 16-position).toInt(); val start = position
            repeat(n) { destination[offsetFrames+it] = .25f }; position += n
            return MediaAudioRead(n, start, start*1000000000L/48000, position == 16L)
        }
        override suspend fun seek(frame: Long): Long { position = minOf(frame, 16); return position }
        override suspend fun closeAndJoin() { closed++ }
    }
    private class Factory : MediaFactory {
        override val bufferBytes = 65536
        val decoders = mutableListOf<Decoder>()
        var closed = 0
        var opening: (suspend () -> Unit)? = null
        override suspend fun openAudio(source: RandomAccessSource, options: MediaDecodeOptions): MediaDecoderDriver {
            opening?.invoke(); return Decoder().also { decoders += it }
        }
        override suspend fun closeAndJoin() { closed++ }
    }
    private fun TestScope.runtime(factory: Factory = Factory(), count: Int = 8, bytes: Int = 64*1024*1024) =
        MediaRuntime(factory, MediaRuntimeOptions(count, bytes), StandardTestDispatcher(testScheduler))

    @Test fun countBudgetAndSourceLeasesCoverPendingOpens() = runTest {
        val factory = Factory(); val root = runtime(factory, count = 1)
        val entered = CompletableDeferred<Unit>(); factory.opening = { entered.complete(Unit); awaitCancellation() }
        val input = Input(); val pending = async { runCatching { root.openAudio(input) } }; entered.await()
        assertEquals(1, root.decoderCount)
        val rejected = Input()
        assertEquals(MediaFailure.Limit, assertFailsWith<MediaException> { root.openAudio(rejected) }.kind)
        assertEquals(1, rejected.closed)
        root.closeAndJoin(); assertTrue(pending.await().isFailure)
        assertEquals(1, input.closed); assertEquals(0, root.decoderCount); assertEquals(0, root.bufferBytesReserved); assertEquals(1, factory.closed)
    }
    @Test fun storageRejectionClosesOwnedButPreservesBorrowedSources() = runTest {
        val root = runtime(bytes = 65536)
        val owned = Input(); val borrowed = Input()
        assertEquals(MediaFailure.Limit, assertFailsWith<MediaException> { root.openAudio(owned) }.kind)
        assertFailsWith<MediaException> { root.openAudio(borrowed, closeSource = false) }
        assertEquals(1, owned.closed); assertEquals(0, borrowed.closed); assertEquals(0, root.decoderCount)
        root.closeAndJoin()
    }
    @Test fun invalidRangesDoNotConsumeOrPoisonDecoder() = runTest {
        val factory = Factory(); val root = runtime(factory); val input = Input(); val decoder = root.openAudio(input)
        assertFailsWith<IllegalArgumentException> { decoder.read(FloatArray(2), -1, 1) }
        assertFailsWith<IllegalArgumentException> { decoder.seek(-1) }
        val output = FloatArray(6) { .75f }; assertEquals(4, decoder.read(output, 1, 4).frames)
        assertEquals(.75f, output.first()); assertEquals(.75f, output.last()); assertEquals(4L, factory.decoders.single().position)
        assertEquals(MediaDecoderState.Ready, decoder.state.value)
        root.closeAndJoin(); assertEquals(1, input.closed)
    }
    @Test fun eofCanSeekAndBorrowedInputRemainsOwnedByCaller() = runTest {
        val root = runtime(); val input = Input(); val decoder = root.openAudio(input, closeSource = false)
        assertTrue(decoder.read(FloatArray(32)).end); assertEquals(MediaDecoderState.EndOfStream, decoder.state.value)
        assertEquals(7L, decoder.seek(7)); assertEquals(MediaDecoderState.Ready, decoder.state.value)
        assertEquals(7L, decoder.read(FloatArray(2)).firstFrame)
        decoder.closeAndJoin(); root.closeAndJoin(); assertEquals(0, input.closed)
    }
    @Test fun terminalDriverErrorLatchesAndReleasesOnlyThatDecoder() = runTest {
        val factory = Factory(); val root = runtime(factory); val input = Input(); val decoder = root.openAudio(input)
        val other = root.openAudio(Input()); val failure = MediaException(MediaFailure.Decode, "broken packet")
        factory.decoders.first().reading = { throw failure }
        assertSame(failure, assertFailsWith<MediaException> { decoder.read(FloatArray(1)) })
        assertSame(failure, assertFailsWith<MediaException> { decoder.seek(0) })
        assertSame(failure, (decoder.state.value as MediaDecoderState.Failed).error)
        assertEquals(1, input.closed); assertEquals(1, root.decoderCount); assertEquals(1, other.read(FloatArray(1)).frames)
        root.closeAndJoin(); assertEquals(1, factory.decoders.first().closed)
    }
    @Test fun cancellationJoinsReadFinalizersBeforeClosingSources() = runTest {
        val factory = Factory(); val root = runtime(factory); val input = Input(); val decoder = root.openAudio(input)
        val entered = CompletableDeferred<Unit>(); val finishing = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        factory.decoders.single().reading = {
            try { entered.complete(Unit); awaitCancellation() }
            finally { withContext(NonCancellable) { finishing.complete(Unit); release.await() } }
        }
        val reading = launch { decoder.read(FloatArray(1)) }; entered.await(); reading.cancel(); finishing.await()
        runCurrent(); assertEquals(0, input.closed); assertEquals(0, factory.decoders.single().closed)
        release.complete(Unit); reading.join(); assertEquals(1, input.closed); assertEquals(0, root.decoderCount)
        assertEquals(MediaDecoderState.Closed, decoder.state.value); root.closeAndJoin()
    }
    @Test fun concurrentRootCloseWaitsForSourceCloseAndSharesFailure() = runTest {
        val factory = Factory(); val root = runtime(factory); val input = Input(); root.openAudio(input)
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val failure = IllegalStateException("close failed")
        input.closing = { entered.complete(Unit); release.await(); throw failure }
        val first = async { runCatching { root.closeAndJoin() } }; entered.await()
        val second = async { runCatching { root.closeAndJoin() } }; runCurrent()
        assertFalse(first.isCompleted); assertFalse(second.isCompleted); assertEquals(0, factory.closed)
        release.complete(Unit); assertSame(failure, first.await().exceptionOrNull()); assertSame(failure, second.await().exceptionOrNull())
        assertEquals(1, input.closed); assertEquals(1, factory.closed); assertEquals(0, root.decoderCount)
    }
    @Test fun sourceCleanupOwnerWaitsForOtherCleanupAndReleasesReferences() = runTest {
        val root = runtime(); val input = Input(); val owner = MediaSourceOwner(root, input, true)
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        input.closing = { entered.complete(Unit); release.await() }
        val first = launch { owner.close() }; entered.await(); val second = launch { owner.close() }; runCurrent()
        assertFalse(first.isCompleted); assertFalse(second.isCompleted)
        release.complete(Unit); joinAll(first, second); owner.close(); assertEquals(1, input.closed); root.closeAndJoin()
    }
    @Test fun sourceCallbacksAndInheritedChildrenCannotReenterTheirRuntime() = runTest {
        val factory = Factory(); val root = runtime(factory)
        factory.opening = {
            assertEquals(MediaFailure.Busy, assertFailsWith<MediaException> { root.closeAndJoin() }.kind)
            coroutineScope { async { assertEquals(MediaFailure.Busy, assertFailsWith<MediaException> { root.closeAndJoin() }.kind) }.await() }
        }
        val decoder = root.openAudio(Input()); factory.decoders.single().reading = {
            assertEquals(MediaFailure.Busy, assertFailsWith<MediaException> { decoder.seek(0) }.kind)
        }
        decoder.read(FloatArray(1)); root.closeAndJoin()
    }
    @Test fun failedOpenReleasesSourceAndQuotaAndCanRetry() = runTest {
        val factory = Factory(); val root = runtime(factory, count = 1); val input = Input()
        factory.opening = { throw MediaException(MediaFailure.Unsupported, "unknown codec") }
        assertEquals(MediaFailure.Unsupported, assertFailsWith<MediaException> { root.openAudio(input) }.kind)
        assertEquals(0, root.decoderCount); assertEquals(1, input.closed)
        factory.opening = null; root.openAudio(Input()); root.closeAndJoin()
    }
    @Test fun exact64BitMetadataAndErrorsAreValidated() {
        val options = MediaDecodeOptions(trackId = UInt.MAX_VALUE, maximumSourceBytes = Long.MAX_VALUE)
        assertTrue(options.json().contains(Long.MAX_VALUE.toString())); assertTrue(options.json().contains(UInt.MAX_VALUE.toString()))
        val json = """{"track_id":4294967295,"container":"wav","codec":"pcm","sample_rate":48000,"channels":2,"channel_layout":"positioned:3","total_frames":9223372036854775807,"duration_nanos":null,"first_frame":9007199254740993,"position_accuracy_frames":1}"""
        val info = mediaInfo(json, options); assertEquals(Long.MAX_VALUE, info.totalFrames); assertEquals(9007199254740993L, info.firstFrame)
        assertFailsWith<MediaException> { mediaInfo(json.replace("48000", "0"), options) }
        assertEquals(MediaFailure.Decode, mediaError("""{"kind":"Decode","message":"bad"}""").kind)
    }
}
