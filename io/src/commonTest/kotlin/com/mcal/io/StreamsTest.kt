package com.mcal.io

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class StreamsTest {
    @Test fun boundedCursorsRespectTheirRegionIncludingEmptyReadsAndOverflow() = runTest {
        ByteArraySource(byteArrayOf(1, 2, 3, 4, 5)).use { owner ->
            owner.source(1, closeUnderlying = false, length = 2).use { cursor ->
                val data = ByteArray(9) { -1 }
                assertEquals(2, cursor.read(data, 3, 6))
                assertContentEquals(byteArrayOf(-1, -1, -1, 2, 3, -1, -1, -1, -1), data)
                assertEquals(-1, cursor.read(data))
                assertEquals(0, cursor.read(data, 9, 0))
                assertFailsWith<IllegalArgumentException> { cursor.read(data, 9, 1) }
            }
            owner.source(5, closeUnderlying = false, length = 0).use { assertEquals(-1, it.read(ByteArray(1))) }
            owner.source(4, closeUnderlying = false, length = 3).use { assertContentEquals(byteArrayOf(5), it.readByteArray(10)) }
            assertFailsWith<IllegalArgumentException> { owner.source(Long.MAX_VALUE, length = 1) }
            assertFailsWith<IllegalArgumentException> { owner.source(length = -1) }
            assertEquals(5L, owner.size())
        }
    }
    @Test fun partialReadsAndOffsetsArePreservedWithoutBorrowingInput() = runTest {
        val original = ByteArray(9) { it.toByte() }
        val source = ByteArraySource(original)
        original.fill(99)
        source.use {
            val a = ByteArray(5) { -1 }
            assertEquals(3, source.read(a, 1, 3)); assertContentEquals(byteArrayOf(-1, 0, 1, 2, -1), a)
            assertEquals(2, source.readAt(7, a, 2, 3)); assertContentEquals(byteArrayOf(-1, 0, 7, 8, -1), a)
            assertEquals(3, source.read(a, 0, 3)); assertContentEquals(byteArrayOf(3, 4, 5), a.copyOf(3))
            assertEquals(-1, source.readAt(Long.MAX_VALUE - 1, a, 0, 1))
            assertEquals(0, source.readAt(9, a, 5, 0))
            assertFailsWith<IllegalArgumentException> { source.read(a, Int.MAX_VALUE, 2) }
            assertFailsWith<IllegalArgumentException> { source.readAt(Long.MAX_VALUE, a, 0, 1) }
        }
        assertFailsWith<IllegalStateException> { source.size() }
    }
    @Test fun independentCursorsDoNotMoveTheSharedReaderAndDoNotCloseABorrowedOwner() = runTest {
        ByteArraySource(byteArrayOf(10, 11, 12, 13)).use { shared ->
            val a = shared.source(1, false); val b = shared.source(2, false)
            val value = ByteArray(1)
            a.use { assertEquals(1, it.read(value)); assertEquals(11, value.single().toInt()) }
            b.use { assertEquals(1, it.read(value)); assertEquals(12, value.single().toInt()) }
            assertEquals(4L, shared.size())
            assertEquals(1, shared.read(value)); assertEquals(10, value.single().toInt())
        }
    }
    @Test fun sparseWritesAndTruncationNeverExposeDiscardedBytes() = runTest {
        ByteArraySink(16).use { output ->
            output.write(byteArrayOf(1, 2, 3, 4))
            output.resize(2); output.resize(6)
            assertContentEquals(byteArrayOf(1, 2, 0, 0, 0, 0), output.snapshot())
            output.writeAt(8, byteArrayOf(9))
            assertContentEquals(byteArrayOf(1, 2, 0, 0, 0, 0, 0, 0, 9), output.snapshot())
            val owned = output.snapshot(); owned.fill(99)
            assertEquals(1, output.snapshot().first().toInt())
            assertFailsWith<IoLimitException> { output.resize(17) }
            assertFailsWith<IoLimitException> { output.writeAt(Long.MAX_VALUE - 1, byteArrayOf(1)) }
        }
    }
    @Test fun streamingCopyIsBoundedAndReportsOnlyWrittenBytes() = runTest {
        val progress = mutableListOf<Long>()
        ByteArraySink(20).use { output ->
            ByteArraySource(ByteArray(20) { it.toByte() }).use { source ->
                assertEquals(20L, source.copyTo(output, 20, 7, progress::add))
                assertContentEquals(ByteArray(20) { it.toByte() }, output.snapshot())
            }
            assertEquals(listOf(7L, 14L, 20L), progress)
        }
        ByteArraySource(ByteArray(21)).use { source ->
            ByteArraySink(20).use { output ->
                assertFailsWith<IoLimitException> { source.copyTo(output, 20, 7) }
                assertTrue(output.size() <= 20)
            }
        }
        ByteArraySource(byteArrayOf()).use { assertContentEquals(byteArrayOf(), it.readByteArray(0)) }
    }
    @Test fun brokenSourcesCannotSpinForeverOrSilentlyTruncate() = runTest {
        for (result in listOf(0, -2, 5)) {
            val source = object : Source {
                override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int = result
                override suspend fun close() { }
            }
            assertFailsWith<IoException> { source.readFully(ByteArray(4)) }
            ByteArraySink(4).use { output -> assertFailsWith<IoException> { source.copyTo(output, bufferSize = 4) } }
        }
        ByteArraySource(byteArrayOf(1)).use { assertFailsWith<EndOfSourceException> { it.readFully(ByteArray(2)) } }
    }
    @Test fun cancellationStillAwaitsCloseAndKeepsTheOriginalFailure() = runTest {
        val closed = CompletableDeferred<Unit>()
        val original = IllegalStateException("operation")
        val closeError = IllegalArgumentException("close")
        val resource = object : IoResource {
            override suspend fun close() { yield(); closed.complete(Unit); throw closeError }
        }
        assertSame(original, assertFailsWith<IllegalStateException> { resource.use { throw original } })
        assertEquals(listOf(closeError), original.suppressedExceptions)
        assertTrue(closed.isCompleted)
        var cancellationClosed = false
        val child = launch {
            object : IoResource {
                override suspend fun close() { yield(); cancellationClosed = true }
            }.use { awaitCancellation() }
        }
        yield(); child.cancelAndJoin(); assertTrue(cancellationClosed)
    }
}
