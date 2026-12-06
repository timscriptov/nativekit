@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.zip

import com.mcal.io.*
import kotlin.js.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.khronos.webgl.*
import org.w3c.files.Blob
import kotlin.test.*

private external interface ZipTestDirectory : JsAny {
    fun getFileHandle(name: String, options: JsAny): Promise<BrowserFileHandle>
    fun removeEntry(name: String): Promise<JsAny?>
}
private fun directory(): Promise<ZipTestDirectory> = js("navigator.storage.getDirectory()")
private fun create(): JsAny = js("({create: true})")
private fun fileName(): String = js("'nativekit-zip-' + crypto.randomUUID()")
private fun asset(name: String): String = js("new URL('/nativekit-zip-test/' + name, globalThis.location.href).href")
private external interface DelayedZip : JsAny {
    fun created(): Promise<JsAny?>
    fun release()
    fun closed(): Promise<JsAny?>
}
private fun delayed(url: String): Promise<DelayedZip> = js("import(/* webpackIgnore: true */ url)")

class WasmZipTest {
    private suspend fun runtime(): ZipRuntime = ZipRuntime.open()
    @Test fun sourceBridgeSettlesErrorsWithoutCancellingItsCallingOperation() = runTest {
        val failure = IoException("Input device failed")
        val source = object : RandomAccessSource {
            override suspend fun size(): Long = 1
            override suspend fun readAt(position: Long, destination: ByteArray, offset: Int, length: Int): Int = throw failure
            override suspend fun close() {}
        }
        val bridge = WasmZipSourceBridge(source, 1, currentCoroutineContext())
        assertFails { bridge.provider.read(0.0, 1).await() }
        assertSame(failure, bridge.failure)
        currentCoroutineContext().ensureActive()
    }
    @Test fun typedZipWritesOpfsAndCopiesEntryStreamsWithinTheSameRuntime() = runTest {
        val directory = directory().await(); val name = fileName(); val handle = directory.getFileHandle(name, create()).await()
        try {
            runtime().use { runtime ->
                val payload = ByteArray(150_000) { (it * 17 + it / 31).toByte() }
                val destination = BrowserFiles.openWrite(handle).sink()
                runtime.createArchive(destination).use { archive ->
                    ByteArraySource(payload).use { archive.addFile("folder/данные.bin", it) }
                    ByteArraySource("123456789".encodeToByteArray()).use { archive.addFile("crc.txt", it, ZipCompression.Stored) }
                    archive.finish()
                }
                runtime.openArchive(BrowserFiles.openRead(handle)).use { archive ->
                    assertEquals(2, archive.entries.size)
                    assertEquals("folder/данные.bin", archive.entries[0].safeName)
                    assertEquals(0xcbf43926u, archive.entries[1].crc32)
                    val copied = ByteArraySink(512 * 1024)
                    runtime.createArchive(copied, closeSink = false).use { writer ->
                        archive.openEntry(0).use { entry ->
                            assertFalse(entry.verified)
                            writer.addFile("copied.bin", entry)
                            assertTrue(entry.verified)
                        }
                        writer.finish()
                    }
                    runtime.openArchive(ByteArraySource(copied.snapshot())).use { result ->
                        result.openEntry(0).use { entry ->
                            assertContentEquals(payload, entry.readByteArray(payload.size))
                            assertTrue(entry.verified)
                        }
                    }
                    copied.close()
                    val child = archive.openEntry(0)
                    archive.close(); child.close()
                    assertFailsWith<IllegalStateException> { child.read(ByteArray(1)) }
                }
            }
        } finally { withContext(NonCancellable) { directory.removeEntry(name).await() } }
    }
    @Test fun cancellingASinkWriteAbortsOnlyThatWriterAndClosesItsOwnedFile() = runTest {
        val directory = directory().await(); val name = fileName(); val handle = directory.getFileHandle(name, create()).await()
        try {
            runtime().use { runtime ->
                val output = BrowserFiles.openWrite(handle).sink()
                val entered = CompletableDeferred<Unit>(); var closed = 0
                val blocked = object : Sink {
                    override suspend fun write(source: ByteArray, offset: Int, length: Int) { entered.complete(Unit); awaitCancellation() }
                    override suspend fun flush() { output.flush() }
                    override suspend fun close() { closed++; output.close() }
                }
                val writer = runtime.createArchive(blocked)
                val writing = launch { ByteArraySource(byteArrayOf(1, 2, 3)).use { writer.addFile("cancelled", it) } }
                entered.await(); writing.cancelAndJoin()
                assertFailsWith<IllegalStateException> { writer.finish() }
                writer.close(); writer.close(); assertEquals(1, closed)
                BrowserFiles.openRead(handle).use { assertEquals(0L, it.size()) }
                val next = ByteArraySink(8192)
                runtime.createArchive(next, closeSink = false).use { archive ->
                    ByteArraySource(byteArrayOf(9)).use { archive.addFile("valid", it) }; archive.finish()
                }
                runtime.openArchive(ByteArraySource(next.snapshot())).use { archive ->
                    archive.openEntry(0).use { assertContentEquals(byteArrayOf(9), it.readByteArray(1)) }
                }
                next.close()
            }
        } finally { withContext(NonCancellable) { directory.removeEntry(name).await() } }
    }
    @Test fun cancellingLoadingDisposesTheActualWorkerReturnedAfterCancellation() = runTest {
        val url = asset("delayed-nativekit-zip.mjs"); val delayed = delayed(url).await()
        val loading = launch { WasmZipRuntime.load(url).use { fail("Cancelled load returned a runtime") } }
        delayed.created().await(); loading.cancelAndJoin()
        delayed.release(); delayed.closed().await()
    }
}
