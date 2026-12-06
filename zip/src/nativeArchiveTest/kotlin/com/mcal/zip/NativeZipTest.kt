@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.zip

import com.mcal.io.*
import kotlinx.atomicfu.atomic
import kotlinx.cinterop.toKString
import kotlinx.coroutines.*
import platform.posix.getenv
import kotlin.test.*

class NativeZipTest {
    private suspend fun runtime(): NativeZipRuntime = NativeZipRuntime.open(checkNotNull(getenv("NATIVEKIT_ZIP_LIBRARY")?.toKString()))
    private suspend fun fixture(runtime: NativeZipRuntime, payload: ByteArray): ByteArray {
        val destination = ByteArraySink(512 * 1024)
        try {
            runtime.createArchive(destination, closeSink = false).use { archive ->
                archive.addDirectory("folder")
                ByteArraySource(payload).use { archive.addFile("folder/данные.bin", it) }
                archive.finish()
            }
            return destination.snapshot()
        } finally { destination.close() }
    }
    @Test fun anEntryCanBeCopiedIntoAnotherArchiveOnTheSameRuntime() = runBlocking<Unit> {
        runtime().use { runtime ->
            val payload = ByteArray(150_000) { (it * 17).toByte() }
            val input = runtime.openArchive(ByteArraySource(fixture(runtime, payload)))
            val output = ByteArraySink(512 * 1024)
            runtime.createArchive(output, closeSink = false).use { writer ->
                input.openEntry(1).use { entry -> writer.addFile("copied.bin", entry); assertTrue(entry.verified) }
                writer.finish()
            }
            input.close()
            runtime.openArchive(ByteArraySource(output.snapshot())).use { copied ->
                copied.openEntry(0).use { assertContentEquals(payload, it.readByteArray(payload.size)) }
            }
            output.close()
        }
    }
    @Test fun foreignCallbacksRejectRuntimeReentryWithoutBlockingOtherArchives() = runBlocking<Unit> {
        runtime().use { runtime ->
            val payload = byteArrayOf(1, 2, 3)
            val encoded = fixture(runtime, payload)
            val existing = runtime.openArchive(ByteArraySource(encoded))
            val source = object : RandomAccessSource {
                override suspend fun size(): Long = encoded.size.toLong()
                override suspend fun readAt(position: Long, destination: ByteArray, offset: Int, length: Int): Int {
                    existing.openEntry(1).close()
                    error("Reentry should have failed")
                }
                override suspend fun close() {}
            }
            assertFailsWith<IllegalStateException> { runtime.openArchive(source) }
            existing.openEntry(1).use { assertContentEquals(payload, it.readByteArray(payload.size)) }
            existing.close()
        }
    }
    @Test fun actualRustRuntimeStreamsOwnedIoResourcesAndChecksIntegrityOnlyAtEof() = runBlocking<Unit> {
        runtime().use { runtime ->
            val payload = ByteArray(190_000) { (it * 17 + it / 31).toByte() }
            val encoded = fixture(runtime, payload)
            val source = ByteArraySource(encoded)
            runtime.openArchive(source).use { archive ->
                assertEquals(2, archive.entries.size)
                assertEquals(ZipEntryKind.Directory, archive.entries[0].kind)
                assertEquals("folder/данные.bin", archive.entries[1].safeName)
                val a = archive.openEntry(1); val b = archive.openEntry(1)
                a.use { input ->
                    assertFalse(input.verified)
                    assertContentEquals(payload, input.readByteArray(payload.size))
                    assertTrue(input.verified)
                }
                b.use { assertEquals(payload[0], ByteArray(1).also { bytes -> assertEquals(1, it.read(bytes)) }[0]) }
            }
            assertFailsWith<IllegalStateException> { source.size() }
        }
    }
    @Test fun cancellationInsideARealForeignReadCallbackClosesWithoutLosingTheSourceOwner() = runBlocking<Unit> {
        runtime().use { runtime ->
            val source = ByteArraySource(fixture(runtime, byteArrayOf(1, 2, 3)))
            val gate = atomic(false); val entered = CompletableDeferred<Unit>(); val closed = atomic(0)
            val wrapper = object : RandomAccessSource {
                override suspend fun size(): Long = source.size()
                override suspend fun readAt(position: Long, destination: ByteArray, offset: Int, length: Int): Int {
                    if (gate.value) { entered.complete(Unit); awaitCancellation() }
                    return source.readAt(position, destination, offset, length)
                }
                override suspend fun close() { closed.incrementAndGet(); source.close() }
            }
            val archive = runtime.openArchive(wrapper); val entry = archive.openEntry(1)
            gate.value = true
            val reading = launch { entry.read(ByteArray(16)) }
            withTimeout(10_000) { entered.await() }; reading.cancelAndJoin()
            assertFalse(entry.verified)
            archive.close(); entry.close(); archive.close()
            assertEquals(1, closed.value)
        }
    }
    @Test fun writerPreservesTheSinkFailureAndNeverFinalizesTheFailedPrefix() = runBlocking<Unit> {
        runtime().use { runtime ->
            val bytes = ByteArraySink(8192); val broken = atomic(false); var closed = 0
            val failure = IoException("device write failed")
            val output = object : Sink {
                override suspend fun write(source: ByteArray, offset: Int, length: Int) {
                    if (broken.value) throw failure
                    bytes.write(source, offset, length)
                }
                override suspend fun flush() { bytes.flush() }
                override suspend fun close() { closed++ }
            }
            val input = object : Source {
                override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int {
                    destination[offset] = 17; broken.value = true; return 1
                }
                override suspend fun close() {}
            }
            val writer = runtime.createArchive(output)
            assertSame(failure, assertFailsWith<IoException> { writer.addFile("a", input, ZipCompression.Stored) })
            val prefix = bytes.snapshot()
            writer.close(); writer.close()
            assertContentEquals(prefix, bytes.snapshot()); assertEquals(1, closed)
            bytes.close()
        }
    }
    @Test fun runtimeCloseCanWinTheRaceWithAFailedOpeningAndStillDisposesItsSourceOnce() = runBlocking<Unit> {
        val runtime = runtime(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val closed = atomic(0); val bytes = ByteArraySource(byteArrayOf(1, 2, 3))
        val source = object : RandomAccessSource {
            override suspend fun size(): Long { entered.complete(Unit); release.await(); return bytes.size() }
            override suspend fun readAt(position: Long, destination: ByteArray, offset: Int, length: Int): Int = bytes.readAt(position, destination, offset, length)
            override suspend fun close() { closed.incrementAndGet(); bytes.close() }
        }
        supervisorScope {
            val opening = async { runtime.openArchive(source) }
            entered.await()
            val closing = async { runtime.close() }
            yield(); release.complete(Unit)
            assertFailsWith<ZipException> { opening.await() }; closing.await()
        }
        assertEquals(1, closed.value); runtime.close()
    }
}
