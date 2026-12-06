@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.io

import kotlin.js.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

private external interface TestDirectory : JsAny {
    fun getFileHandle(name: String, options: JsAny): Promise<BrowserFileHandle>
    fun removeEntry(name: String): Promise<JsAny?>
}
private fun directory(): Promise<TestDirectory> = js("navigator.storage.getDirectory()")
private fun create(): JsAny = js("({create: true})")
private fun fileName(): String = js("'nativekit-io-' + crypto.randomUUID()")

class BrowserFileWriterTest {
    @Test fun realOpfsWriterCommitsFlushesSeeksAndResizesWithoutChangingOtherBytes() = runTest {
        val directory = directory().await(); val name = fileName()
        val handle = directory.getFileHandle(name, create()).await()
        try {
            val payload = ByteArray(140_000) { (it * 17 + 1).toByte() }
            BrowserFiles.openWrite(handle).use { output ->
                output.writeAt(5, payload)
                assertEquals(140_005L, output.size())
                output.flush()
                BrowserFiles.openRead(handle).use { input ->
                    assertEquals(140_005L, input.size())
                    val actual = ByteArray(payload.size)
                    assertEquals(payload.size, input.readAt(5, actual))
                    assertContentEquals(payload, actual)
                    val quiet = ByteArray(5) { -1 }; input.readAt(0, quiet); assertContentEquals(ByteArray(5), quiet)
                }
                output.resize(9); assertEquals(9L, output.size())
            }
            BrowserFiles.openWrite(handle, FileWriteMode.OpenExisting).use { it.writeAt(1, byteArrayOf(-1)) }
            BrowserFiles.openRead(handle).use { input ->
                assertEquals(9L, input.size())
                input.source(closeUnderlying = false).use { source ->
                    assertContentEquals(byteArrayOf(0, -1, 0, 0, 0) + payload.copyOf(4), source.readByteArray(9))
                }
            }
            BrowserFiles.openWrite(handle).use { assertEquals(0L, it.size()) }
            BrowserFiles.openRead(handle).use { assertEquals(0L, it.size()) }
        } finally { withContext(NonCancellable) { directory.removeEntry(name).await() } }
    }

    @Test fun cancelledOpeningAbortsARealWriterThatThePlatformReturnsLate() = runTest {
        val directory = directory().await(); val name = fileName()
        val handle = directory.getFileHandle(name, create()).await()
        val original = byteArrayOf(1, -128, -1, 4)
        var delayed: DelayedHandle? = null
        try {
            BrowserFiles.openWrite(handle).use { it.writeAt(0, original) }
            val gated = delayedHandle(handle); delayed = gated
            val opening = launch { BrowserFiles.openWrite(gated).use { fail("Cancelled opening returned a writer") } }
            gated.created().await(); opening.cancelAndJoin()
            gated.release(); withTimeout(5_000) { gated.aborted().await() }
            BrowserFiles.openRead(handle).use { input ->
                input.source(closeUnderlying = false).use { assertContentEquals(original, it.readByteArray(4)) }
            }
        } finally {
            withContext(NonCancellable) {
                delayed?.release()
                directory.removeEntry(name).await()
            }
        }
    }
}

private external interface DelayedHandle : BrowserFileHandle {
    fun created(): Promise<JsAny?>
    fun release()
    fun aborted(): Promise<JsAny?>
}
// Only promise settlement is gated; all file operations use the actual browser OPFS handle.
private fun delayedHandle(original: BrowserFileHandle): DelayedHandle = js("""(() => {
    let created, release, aborted;
    const entered = new Promise(resolve => { created = resolve; });
    const gate = new Promise(resolve => { release = resolve; });
    const closed = new Promise(resolve => { aborted = resolve; });
    return {
        getFile: () => original.getFile(),
        createWritable: async options => {
            const writer = await original.createWritable(options);
            created(); await gate;
            return {
                seek: position => writer.seek(position),
                write: bytes => writer.write(bytes),
                truncate: size => writer.truncate(size),
                close: () => writer.close(),
                abort: async () => { try { await writer.abort(); } finally { aborted(); } }
            };
        },
        created: () => entered,
        release: () => release(),
        aborted: () => closed
    };
})()""")
