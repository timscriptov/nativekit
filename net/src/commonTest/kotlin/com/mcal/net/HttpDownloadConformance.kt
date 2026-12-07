package com.mcal.net

import com.mcal.io.*
import kotlinx.coroutines.*
import kotlin.random.Random
import kotlin.test.*

/** The same public-API scenarios run against actual native and browser drivers/filesystems. */
class HttpDownloadConformance(private val base: String, private val clientFactory: suspend () -> HttpClient) {
    private val nonce = Random.nextLong().toULong().toString(16)
    private val app = "nativekit.net.download-$nonce"
    private fun url(mode: String) = "$base/download/$mode?case=$nonce"
    private fun expected(changed: Boolean = false) = ByteArray(300017) { ((it * 13 + if (changed) 17 else 7) % 251).toByte() }
    private suspend fun bytes(files: FileSystem, path: String) = files.openRead(path).source().use { it.readByteArray(400000) }
    private suspend fun partial(files: FileSystem, path: String): Long = assertNotNull(files.info(path)?.size).also {
        assertTrue(it in 1 until 300017L, "Expected a persisted partial response, got $it bytes")
    }
    private suspend fun scenario(block: suspend (HttpClient, FileSystem, HttpDownloads) -> Unit) {
        val client = clientFactory()
        try { val files = FileSystem.applicationData(app); block(client, files, HttpDownloads(client, files)) }
        finally { client.closeAndJoin() }
    }
    suspend fun resumesAfterFailureAcrossNewFactoriesAndRecognizesCompletedFiles() = scenario { oldClient, files, first ->
        assertFailsWith<NetworkException> { first.download(url("stable"), "media/photo.bin") }
        val size = partial(files, "media/photo.bin")
        oldClient.closeAndJoin()
        val client = clientFactory()
        try {
            val reopened = FileSystem.applicationData(app)
            val next = HttpDownloads(client, reopened)
            val result = next.download(url("stable"), "media/photo.bin")
            assertEquals(size, result.resumedFrom); assertEquals(300017L, result.bytes)
            assertContentEquals(expected(), bytes(reopened, result.path))
            val complete = next.download(url("stable"), "media/photo.bin")
            assertEquals(complete.bytes, complete.resumedFrom)
            assertContentEquals(expected(), bytes(reopened, complete.path))
        } finally { client.closeAndJoin() }
    }
    suspend fun aNewEntityReplacesTheOldPrefix() = scenario { _, files, downloads ->
        assertFailsWith<NetworkException> { downloads.download(url("changed"), "changed.bin") }
        partial(files, "changed.bin")
        val result = downloads.download(url("changed"), "changed.bin")
        assertEquals(0L, result.resumedFrom); assertEquals("\"two\"", result.etag)
        assertContentEquals(expected(true), bytes(files, result.path))
    }
    suspend fun redirectsCannotReuseAnotherResourcesEntityTag() = scenario { _, files, downloads ->
        assertFailsWith<NetworkException> { downloads.download(url("moved"), "moved.bin") }
        partial(files, "moved.bin")
        val result = downloads.download(url("moved"), "moved.bin")
        assertEquals(0L, result.resumedFrom); assertEquals("\"stable\"", result.etag)
        assertContentEquals(expected(true), bytes(files, result.path))
    }
    suspend fun missingValidatorsAndIgnoredRangesRestartSafely() = scenario { _, files, downloads ->
        for (mode in listOf("ignore", "noetag")) {
            val path = "$mode.bin"
            assertFailsWith<NetworkException> { downloads.download(url(mode), path) }
            partial(files, path)
            val result = downloads.download(url(mode), path)
            assertEquals(0L, result.resumedFrom)
            assertContentEquals(expected(), bytes(files, path))
        }
    }
    suspend fun invalidRangesAndHttpErrorsKeepTheReceivedPrefix() = scenario { _, files, downloads ->
        for (mode in listOf("wrong", "denied")) {
            val path = "$mode.bin"
            assertFailsWith<NetworkException> { downloads.download(url(mode), path) }
            val before = bytes(files, path)
            if (mode == "wrong") assertFailsWith<NetworkException> { downloads.download(url(mode), path) }
            else assertEquals(403, assertFailsWith<HttpStatusException> { downloads.download(url(mode), path) }.status)
            assertContentEquals(before, bytes(files, path))
        }
    }
    suspend fun cancellationCommitsThePrefixAndLimitsRejectBeforeWriting() = scenario { _, files, downloads ->
        assertFailsWith<CancellationException> {
            coroutineScope {
                val prefixWritten = CompletableDeferred<Unit>()
                val receiving = async {
                    downloads.download(url("slow"), "slow.bin", progress = { if (it.downloadedBytes > 0) prefixWritten.complete(Unit) })
                }
                withTimeout(5000) { prefixWritten.await() }
                receiving.cancel(); receiving.await()
            }
        }
        val size = partial(files, "slow.bin")
        val result = downloads.download(url("slow"), "slow.bin")
        assertEquals(size, result.resumedFrom); assertContentEquals(expected(), bytes(files, result.path))
        assertFailsWith<IoLimitException> { downloads.download(url("large"), "large.bin", options = HttpDownloadOptions(maximumBytes = 100)) }
        assertNull(files.info("large.bin"))
    }
    suspend fun segmentedResponsesRespectRequestBudgetsAndResumeOffsets() = scenario { _, files, downloads ->
        val error = assertFailsWith<NetworkException> {
            downloads.download(url("segments"), "segmented.bin", options = HttpDownloadOptions(maximumRequests = 2))
        }
        assertEquals(NetworkFailure.Limit, error.kind)
        val size = partial(files, "segmented.bin"); assertEquals(80000L, size)
        val result = downloads.download(url("segments"), "segmented.bin")
        assertEquals(size, result.resumedFrom); assertContentEquals(expected(), bytes(files, result.path))
        val fresh = downloads.download(url("segments") + "-fresh", "fresh.bin")
        assertEquals(0L, fresh.resumedFrom); assertContentEquals(expected(), bytes(files, fresh.path))
    }
    suspend fun ownershipEmptyResourcesAndResetHaveConsistentSemantics() = scenario { _, files, downloads ->
        files.openWrite("existing.bin").use { it.writeAt(0, "owned".encodeToByteArray()) }
        assertFailsWith<IoException> { downloads.download(url("stable"), "existing.bin") }
        assertContentEquals("owned".encodeToByteArray(), bytes(files, "existing.bin"))
        downloads.reset("existing.bin"); assertNull(files.info("existing.bin"))
        val empty = downloads.download(url("empty"), "existing.bin", options = HttpDownloadOptions(maximumBytes = 0))
        assertEquals(0L, empty.bytes); assertContentEquals(ByteArray(0), bytes(files, empty.path))
        assertFailsWith<NetworkException> { downloads.download(url("bad-first"), "invalid.bin") }
        assertNull(files.info("invalid.bin"))
        // Simulate damaged durable state without altering the received target.
        val journal = files.list(".nativekit-http-downloads", maximumEntries = 10).single()
        files.openWrite(".nativekit-http-downloads/${journal.name}").use { it.writeAt(0, byteArrayOf(-1)) }
        assertFailsWith<IoException> { downloads.download(url("empty"), "existing.bin") }
        assertContentEquals(ByteArray(0), bytes(files, "existing.bin"))
        downloads.reset("existing.bin")
        assertEquals(0L, downloads.download(url("empty"), "existing.bin").bytes)
    }
}
