package com.mcal.media

import com.mcal.io.RandomAccessSource
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.*
import kotlin.math.*
import kotlin.test.*

internal class MediaTestInput(val bytes: ByteArray, private val chunk: Int = 65536) : RandomAccessSource {
    val closed = atomic(0)
    val active = atomic(0)
    val reads = atomic(0)
    val bytesRead = atomic(0)
    val reading = atomic<(suspend () -> Unit)?>(null)
    override suspend fun size(): Long { check(closed.value == 0); return bytes.size.toLong() }
    override suspend fun readAt(position: Long, destination: ByteArray, offset: Int, length: Int): Int {
        check(closed.value == 0 && length in 1..65536); reads.incrementAndGet(); active.incrementAndGet()
        try {
            reading.value?.invoke(); currentCoroutineContext().ensureActive()
            if (position >= bytes.size) return -1
            val count = minOf(length, chunk, bytes.size-position.toInt())
            bytes.copyInto(destination, offset, position.toInt(), position.toInt()+count); bytesRead.addAndGet(count); return count
        } finally { active.decrementAndGet() }
    }
    override suspend fun close() { check(active.value == 0) { "Source closed during its callback" }; assertEquals(1, closed.incrementAndGet()) }
}
internal fun mediaTestWave(frames: Int, channels: Int = 1): ByteArray {
    val bytes = ByteArray(44 + frames*channels*2)
    fun text(at: Int, value: String) { value.encodeToByteArray().copyInto(bytes, at) }
    fun number(at: Int, value: Int, count: Int) { repeat(count) { bytes[at+it] = (value ushr (it*8)).toByte() } }
    text(0,"RIFF"); number(4, bytes.size-8,4); text(8,"WAVEfmt "); number(16,16,4); number(20,1,2)
    number(22,channels,2); number(24,48000,4); number(28,48000*channels*2,4); number(32,channels*2,2); number(34,16,2)
    text(36,"data"); number(40,frames*channels*2,4)
    repeat(frames) { frame -> repeat(channels) { channel -> number(44+(frame*channels+channel)*2, mediaTestSample(frame,channel),2) } }
    return bytes
}
private fun mediaTestSample(frame: Int, channel: Int): Int = ((frame*37+channel*997)%24001)-12000
private fun checkPcm(values: FloatArray, offset: Int, frames: Int, first: Long, channels: Int) {
    repeat(frames) { frame -> repeat(channels) { channel ->
        assertEquals(mediaTestSample(first.toInt()+frame,channel)/32768f, values[(offset+frame)*channels+channel], .000001f)
    } }
}
internal object MediaConformance {
    suspend fun streamingSeekAndEof() {
        val root = openMediaRuntime(); val source = MediaTestInput(mediaTestWave(4096,2))
        try {
            val decoder = root.openAudio(source); assertEquals(48000, decoder.info.format.sampleRate); assertEquals(2, decoder.info.format.channels)
            assertEquals(4096L, decoder.info.totalFrames); assertEquals(1L, decoder.info.positionAccuracyFrames)
            var total = 0L; val buffer = FloatArray(2*139)
            while (true) {
                buffer.fill(.875f); val value = decoder.read(buffer,1,137)
                assertEquals(total, value.firstFrame); assertEquals(total*1000000000L/48000, value.timestampNanos)
                checkPcm(buffer,1,value.frames,total,2); assertEquals(.875f,buffer.first()); assertEquals(.875f,buffer.last())
                total += value.frames; if (value.end) break
            }
            assertEquals(4096L,total); assertEquals(MediaDecoderState.EndOfStream,decoder.state.value)
            for (at in listOf(23L,4000L,0L,4096L,999999L,37L)) {
                val expected = minOf(at,4096L); assertEquals(expected,decoder.seek(at))
                val value = decoder.read(buffer,1,137); assertEquals(expected,value.firstFrame); checkPcm(buffer,1,value.frames,expected,2)
            }
            decoder.closeAndJoin(); decoder.closeAndJoin(); assertEquals(1,source.closed.value); assertEquals(0,root.decoderCount)
        } finally { root.closeAndJoin() }
        println("MEDIA_STREAM_SEEK_EOF_DONE")
    }
    suspend fun asynchronousShortReadsAndBorrowedInput() {
        val root = openMediaRuntime(); val source = MediaTestInput(mediaTestWave(1024),7); source.reading.value = { yield() }
        try {
            val decoder = root.openAudio(source,closeSource=false); val pcm = FloatArray(1024); var total = 0
            while(total < 1024) { val read = decoder.read(pcm,total,1024-total); check(read.frames>0); total+=read.frames }
            checkPcm(pcm,0,1024,0,1); assertTrue(source.reads.value > 100)
            decoder.closeAndJoin(); assertEquals(0,source.closed.value); source.closeAndJoin()
        } finally { root.closeAndJoin() }
        println("MEDIA_ASYNC_SHORT_READ_DONE")
    }
    suspend fun cancelledReadAndParentCloseJoinCallbacks() = coroutineScope {
        for (rootClose in listOf(false,true)) {
            val root = openMediaRuntime(); val source = MediaTestInput(mediaTestWave(500000))
            try {
                val decoder = root.openAudio(source); val entered = CompletableDeferred<Unit>(); val finishing = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
                source.reading.value = {
                    try { entered.complete(Unit); awaitCancellation() }
                    finally { withContext(NonCancellable) { finishing.complete(Unit); release.await() } }
                }
                val reading = async { runCatching { decoder.seek(450000) } }; entered.await()
                val closing = if (rootClose) async { root.closeAndJoin() } else null
                if (!rootClose) reading.cancel()
                finishing.await(); assertEquals(0,source.closed.value); assertEquals(1,source.active.value)
                release.complete(Unit)
                if (rootClose) { closing!!.await(); assertTrue(reading.await().isFailure) } else reading.join()
                assertEquals(1,source.closed.value); assertEquals(0,source.active.value); assertEquals(0,root.decoderCount)
                assertEquals(MediaDecoderState.Closed,decoder.state.value)
            } finally { root.closeAndJoin() }
        }
        println("MEDIA_CANCEL_JOIN_DONE")
    }
    suspend fun failureAndSourceCallbackReentry() {
        val root = openMediaRuntime(); val source = MediaTestInput(mediaTestWave(500000))
        try {
            source.reading.value = {
                assertEquals(MediaFailure.Busy,assertFailsWith<MediaException>{root.closeAndJoin()}.kind)
                coroutineScope { async { assertEquals(MediaFailure.Busy,assertFailsWith<MediaException>{root.closeAndJoin()}.kind) }.await() }
            }
            val decoder = root.openAudio(source)
            val failure = IllegalStateException("source connection lost")
            source.reading.value = { throw failure }
            val error = assertFailsWith<MediaException> { decoder.seek(450000) }
            assertEquals(MediaFailure.Io,error.kind); assertSame(failure,error.cause)
            assertSame(error,assertFailsWith<MediaException>{decoder.read(FloatArray(1))})
            assertEquals(1,source.closed.value); assertEquals(0,root.decoderCount)
        } finally { root.closeAndJoin() }
        println("MEDIA_FAILURE_REENTRY_DONE")
    }
    suspend fun limitsAndInvalidInput() {
        val root = openMediaRuntime(MediaRuntimeOptions(maximumDecoders=1))
        try {
            val invalid = MediaTestInput(ByteArray(4096))
            assertFailsWith<MediaException> { root.openAudio(invalid) }; assertEquals(1,invalid.closed.value)
            val large = MediaTestInput(mediaTestWave(64))
            assertEquals(MediaFailure.Limit,assertFailsWith<MediaException>{root.openAudio(large,MediaDecodeOptions(maximumSourceBytes=1))}.kind)
            assertEquals(1,large.closed.value)
            val source = MediaTestInput(mediaTestWave(64,2)); val decoder = root.openAudio(source)
            assertFailsWith<IllegalArgumentException>{decoder.read(FloatArray(3))}
            assertFailsWith<IllegalArgumentException>{decoder.read(FloatArray(2),0,2)}
            assertEquals(1,decoder.read(FloatArray(2)).frames)
            val rejected = MediaTestInput(mediaTestWave(64)); assertEquals(MediaFailure.Limit,assertFailsWith<MediaException>{root.openAudio(rejected)}.kind)
            assertEquals(1,rejected.closed.value); decoder.closeAndJoin()
        } finally { root.closeAndJoin() }
        println("MEDIA_LIMITS_DONE")
    }
    suspend fun ioBudgetDoesNotPrefetchOutsideTheRequestedRange() {
        val root = openMediaRuntime(); val source = MediaTestInput(mediaTestWave(500000))
        try {
            assertEquals(MediaFailure.Limit,assertFailsWith<MediaException>{root.openAudio(source,MediaDecodeOptions(maximumIoBytesPerOperation=256))}.kind)
            assertTrue(source.bytesRead.value in 1..256,"Actual IO exceeded operation budget: ${source.bytesRead.value}")
            assertEquals(1,source.closed.value); assertEquals(0,root.decoderCount)
        } finally { root.closeAndJoin() }
        println("MEDIA_IO_BUDGET_DONE")
    }
}
