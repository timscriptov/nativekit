@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, com.mcal.io.BrowserStorageHostApi::class)
package com.mcal.io

import kotlin.js.*
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest

private fun waitBrowser(): Promise<JsAny?> = js("new Promise(resolve=>setTimeout(()=>resolve(null),30))")
class BrowserNewFileTest {
    private val app = "com.example.nativekit-newfile-tests"
    @Test fun commitAndAbortOwnOnlyNewFiles() = runTest {
        val files = FileSystem.applicationData(app)
        files.delete("committed"); files.delete("cancelled")
        val kept = files.browserNewFile("committed")
        kept.writeAt(0, byteArrayOf(1, 2, 3)); kept.commit(); kept.closeAndJoin()
        assertFailsWith<IllegalStateException> { kept.writeAt(0, byteArrayOf(9)) }
        assertContentEquals(byteArrayOf(1, 2, 3), files.openRead("committed").source().use { it.readByteArray(3) })
        val cancelled = files.browserNewFile("cancelled")
        cancelled.writeAt(0, byteArrayOf(4, 5)); cancelled.closeAndJoin()
        assertNull(files.info("cancelled"))
        assertFailsWith<IoException> { files.browserNewFile("committed") }
        assertEquals(3L, files.info("committed")?.size)
        files.delete("committed")
    }
    @Test fun anotherFactoryWaitsForTheOwnedWriterAndCancelledWaiterReleasesItsLease() = runTest {
        val files = FileSystem.applicationData(app)
        val other = FileSystem.applicationData(app)
        files.delete("locked")
        val file = files.browserNewFile("locked")
        val waiter = async { other.openWrite("locked") }
        waitBrowser().await(); assertFalse(waiter.isCompleted)
        waiter.cancelAndJoin()
        file.writeAt(0, byteArrayOf(1)); file.commit(); file.closeAndJoin()
        other.openWrite("locked").close()
        assertEquals(0L, files.info("locked")?.size)
        files.delete("locked")
    }
    @Test fun sdkDeletionWaitsUntilTheNewFileHasCommitted() = runTest {
        val files = FileSystem.applicationData(app)
        files.delete("delete-after-commit")
        val file = files.browserNewFile("delete-after-commit")
        val deletion = async { FileSystem.applicationData(app).delete("delete-after-commit") }
        waitBrowser().await(); assertFalse(deletion.isCompleted)
        file.writeAt(0, byteArrayOf(3)); file.commit(); file.closeAndJoin()
        assertTrue(deletion.await()); assertNull(files.info("delete-after-commit"))
    }
    @Test fun competingCreatorsCannotOverwriteTheCommittedFile() = runTest {
        val files = FileSystem.applicationData(app)
        files.delete("race")
        val file = files.browserNewFile("race")
        val competing = async { runCatching { FileSystem.applicationData(app).browserNewFile("race") }.exceptionOrNull() }
        waitBrowser().await(); assertFalse(competing.isCompleted)
        file.writeAt(0, byteArrayOf(1, 2, 3)); file.commit(); file.closeAndJoin()
        assertIs<IoException>(competing.await())
        assertContentEquals(byteArrayOf(1, 2, 3), files.openRead("race").source().use { it.readByteArray(3) })
        files.delete("race")
    }
}
