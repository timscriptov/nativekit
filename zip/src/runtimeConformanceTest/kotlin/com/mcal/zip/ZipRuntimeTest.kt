package com.mcal.zip

import com.mcal.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

/** This exact source runs on Native and in the browser. No platform types or branches. */
class ZipRuntimeTest {
    private suspend fun encode(runtime: ZipRuntime, bytes: ByteArray, compression: ZipCompression = ZipCompression.Deflated): ByteArray {
        val output = ByteArraySink(bytes.size + 8192)
        try {
            runtime.createArchive(output, closeSink = false).use { writer ->
                ByteArraySource(bytes).use { writer.addFile("file.bin", it, compression) }; writer.finish()
            }
            return output.snapshot()
        } finally { output.close() }
    }
    @Test fun oneApiStreamsAndCopiesArchivesOnEveryHost() = runTest {
        ZipRuntime.open().use { runtime ->
            val payload = ByteArray(150_000) { (it * 17 + it / 31).toByte() }
            val output = ByteArraySink(payload.size + 8192)
            runtime.openArchive(ByteArraySource(encode(runtime, payload))).use { archive ->
                runtime.createArchive(output, closeSink = false).use { writer ->
                    archive.openEntry(0).use { entry -> writer.addFile("copied.bin", entry); assertTrue(entry.verified) }
                    writer.finish()
                }
            }
            runtime.openArchive(ByteArraySource(output.snapshot())).use { archive ->
                assertEquals("copied.bin", archive.entries[0].name)
                archive.openEntry(0).use { assertContentEquals(payload, it.readByteArray(payload.size)); assertTrue(it.verified) }
            }
            output.close()
        }
    }
    @Test fun aRandomAccessSourceBeyondFourGibDoesNotRequireReadingThePrefix() = runTest {
        ZipRuntime.open().use { runtime ->
            val payload = "same API, sparse input".encodeToByteArray()
            val encoded = encode(runtime, payload)
            val prefix = 4L * 1024 * 1024 * 1024 + 17
            var read = 0L; var closed = 0
            val source = object : RandomAccessSource {
                override suspend fun size(): Long = prefix + encoded.size
                override suspend fun readAt(position: Long, destination: ByteArray, offset: Int, length: Int): Int {
                    if (position >= size()) return -1
                    val count = minOf(length.toLong(), size() - position).toInt()
                    destination.fill(0, offset, offset + count)
                    val first = maxOf(position, prefix); val end = minOf(position + count, size())
                    if (first < end) encoded.copyInto(destination, offset + (first - position).toInt(), (first - prefix).toInt(), (end - prefix).toInt())
                    read += count; return count
                }
                override suspend fun close() { closed++ }
            }
            runtime.openArchive(source).use { archive ->
                archive.openEntry(0).use { assertContentEquals(payload, it.readByteArray(payload.size)); assertTrue(it.verified) }
            }
            assertEquals(1, closed); assertTrue(read < 256 * 1024, "Random input read $read bytes")
        }
    }
    @Test fun sourceFailuresPreserveTheirCauseAndCloseOwnedInputOnce() = runTest {
        ZipRuntime.open().use { runtime ->
            val failure = IoException("source device failed"); var closed = 0
            val source = object : RandomAccessSource {
                override suspend fun size(): Long = 1024
                override suspend fun readAt(position: Long, destination: ByteArray, offset: Int, length: Int): Int = throw failure
                override suspend fun close() { closed++ }
            }
            assertSame(failure, assertFailsWith<IoException> { runtime.openArchive(source) })
            assertEquals(1, closed)
        }
    }
    @Test fun cancellationInsideTheInputSourceReleasesTheOperationBeforeClosingItsOwner() = runTest {
        ZipRuntime.open().use { runtime ->
            val encoded = encode(runtime, ByteArray(2 * 1024 * 1024) { (it * 31).toByte() }, ZipCompression.Stored)
            val bytes = ByteArraySource(encoded); var block = false; var closed = 0
            val entered = CompletableDeferred<Unit>()
            val source = object : RandomAccessSource {
                override suspend fun size(): Long = bytes.size()
                override suspend fun readAt(position: Long, destination: ByteArray, offset: Int, length: Int): Int {
                    if (block) { entered.complete(Unit); awaitCancellation() }
                    return bytes.readAt(position, destination, offset, length)
                }
                override suspend fun close() { closed++; bytes.close() }
            }
            val archive = runtime.openArchive(source); val entry = archive.openEntry(0); block = true
            val reading = launch { entry.read(ByteArray(65536)) }
            entered.await(); reading.cancelAndJoin()
            assertFalse(entry.verified)
            archive.close(); entry.close(); archive.close(); assertEquals(1, closed)
        }
    }
}
