package com.mcal.net

import com.mcal.io.*
import kotlinx.coroutines.*
import kotlin.random.Random
import kotlin.test.*

class HttpUploadConformance(private val base: String, private val clientFactory: suspend () -> HttpClient) {
    private val nonce = Random.nextLong().toULong().toString(16)
    private val app = "nativekit.net.upload-$nonce"
    private fun url(mode: String) = "$base/upload/$mode?case=$nonce"
    private fun payload() = ByteArray(300017) { ((it * 17 + 3) % 251).toByte() }
    private suspend fun scenario(block: suspend (HttpClient, FileSystem, TusUploads) -> Unit) {
        val client = clientFactory()
        try {
            val files = FileSystem.applicationData(app)
            files.openWrite("source.bin").use { it.writeAt(0, payload()) }
            block(client, files, TusUploads(client, files))
        } finally { client.closeAndJoin() }
    }
    private suspend fun verify(client: HttpClient, result: TusUploadResult, expected: ByteArray = payload()) {
        client.execute(HttpRequest(result.url)).use { assertContentEquals(expected, it.body.readByteArray(400000)) }
    }
    suspend fun resumesAnIntraChunkPrefixAcrossNewFactories() = scenario { oldClient, _, uploads ->
        assertFailsWith<NetworkException> { uploads.upload(url("cut"), "source.bin") }
        oldClient.closeAndJoin()
        val client = clientFactory()
        try {
            val next = TusUploads(client, FileSystem.applicationData(app))
            val progress = mutableListOf<TusUploadProgress>()
            val result = next.upload(url("cut"), "source.bin", progress = progress::add)
            assertEquals(60001L, result.resumedFrom)
            assertEquals(300017L, result.bytes)
            assertEquals(60001L, progress.first().uploadedBytes)
            assertEquals(300017L, progress.last().uploadedBytes)
            verify(client, result)
            val complete = next.upload(url("cut"), "source.bin")
            assertEquals(result.url, complete.url); assertEquals(result.bytes, complete.resumedFrom)
        } finally { client.closeAndJoin() }
    }
    suspend fun requestBudgetsAndCancellationPreserveConfirmedChunks() = scenario { client, _, uploads ->
        val options = TusUploadOptions(chunkSize = 40000, maximumRequests = 4)
        assertEquals(NetworkFailure.Limit, assertFailsWith<NetworkException> { uploads.upload(url("stable"), "source.bin", options = options) }.kind)
        val resumed = uploads.upload(url("stable"), "source.bin")
        assertEquals(80000L, resumed.resumedFrom); verify(client, resumed)
        assertFailsWith<CancellationException> {
            uploads.upload(url("cancel"), "source.bin", options = options.copy(maximumRequests = 20), progress = {
                if (it.uploadedBytes == 40000L) throw CancellationException("stop between chunks")
            })
        }
        val cancelled = uploads.upload(url("cancel"), "source.bin")
        assertEquals(40000L, cancelled.resumedFrom); verify(client, cancelled)
    }
    suspend fun replacingTheSourceCannotAppendToThePreviousUpload() = scenario { client, files, uploads ->
        assertFailsWith<NetworkException> { uploads.upload(url("stable"), "source.bin", options = TusUploadOptions(chunkSize = 40000, maximumRequests = 3)) }
        val replacement = payload().also { it[123] = 99 }
        files.openWrite("source.bin").use { it.writeAt(0, replacement) }
        val result = uploads.upload(url("stable"), "source.bin")
        assertEquals(0L, result.resumedFrom); verify(client, result, replacement)
        files.openRead("source.bin").source().use { assertContentEquals(replacement, it.readByteArray(400000)) }
    }
    suspend fun remoteConflictsResynchronizeAndEmptyFilesNeedNoPatch() = scenario { client, files, uploads ->
        val conflict = uploads.upload(url("conflict"), "source.bin")
        verify(client, conflict)
        files.openWrite("empty.bin").use { it.resize(0) }
        val empty = uploads.upload(url("empty"), "empty.bin", options = TusUploadOptions(maximumBytes = 0))
        assertEquals(0L, empty.bytes); verify(client, empty, ByteArray(0))
        val complete = uploads.upload(url("empty"), "empty.bin")
        assertEquals(empty.url, complete.url)
    }
    suspend fun protocolErrorsCannotSendBytesToAnotherOriginOrHideWrongOffsets() = scenario { _, _, uploads ->
        assertEquals(NetworkFailure.Redirect, assertFailsWith<NetworkException> { uploads.upload(url("foreign"), "source.bin") }.kind)
        assertEquals(NetworkFailure.Transport, assertFailsWith<NetworkException> { uploads.upload(url("bad-offset"), "source.bin") }.kind)
        assertFailsWith<NetworkException> { uploads.upload(url("bad-metadata"), "source.bin", options = TusUploadOptions(maximumRequests = 2)) }
        assertEquals(NetworkFailure.Transport, assertFailsWith<NetworkException> { uploads.upload(url("bad-metadata"), "source.bin") }.kind)
        assertFailsWith<IllegalArgumentException> { uploads.upload(url("stable"), "source.bin", HttpHeaders(listOf("Upload-Offset" to "1"))) }
        assertFailsWith<IoLimitException> { uploads.upload(url("stable"), "source.bin", options = TusUploadOptions(maximumBytes = 1)) }
    }
    suspend fun expiredUploadsCreateAFreshResource() = scenario { client, _, uploads ->
        assertFailsWith<NetworkException> { uploads.upload(url("expired"), "source.bin") }
        val result = uploads.upload(url("expired"), "source.bin")
        assertEquals(0L, result.resumedFrom); verify(client, result)
    }
    suspend fun resetAndDamagedJournalsNeverDeleteOrModifyTheSource() = scenario { client, files, uploads ->
        val result = uploads.upload(url("stable"), "source.bin")
        val journal = files.list(".nativekit-http-uploads", maximumEntries = 10).single()
        files.openWrite(".nativekit-http-uploads/${journal.name}").use { it.writeAt(0, byteArrayOf(-1)) }
        assertFailsWith<IoException> { uploads.upload(url("stable"), "source.bin") }
        uploads.reset(url("stable"), "source.bin")
        verify(client, result)
        val next = uploads.upload(url("stable"), "source.bin")
        assertNotEquals(result.url, next.url); assertEquals(0L, next.resumedFrom); verify(client, next)
        files.openRead("source.bin").source().use { assertContentEquals(payload(), it.readByteArray(400000)) }
    }
    suspend fun bodyRangesAreRepeatableBorrowedAndBounded() = scenario { client, files, _ ->
        files.openRead("source.bin").use { source ->
            val body = HttpBody.range(source, 100000, 90001)
            repeat(2) {
                client.execute(HttpRequest("$base/echo", "POST", body = body)).use {
                    assertContentEquals(payload().copyOfRange(100000, 190001), it.body.readByteArray(100000))
                }
            }
            client.execute(HttpRequest("$base/echo", "POST", body = HttpBody.range(source, source.size(), 0))).use {
                assertContentEquals(ByteArray(0), it.body.readByteArray(0))
            }
            assertFailsWith<IllegalArgumentException> { client.execute(HttpRequest("$base/echo", "POST", body = HttpBody.range(source, source.size(), 1))) }
            assertEquals(300017L, source.size())
        }
    }
    suspend fun rejectRedirectsNeverContactTheTargetAndStillAllow304() = scenario { client, files, _ ->
        for (raw in if (client.capabilities.rawResponseBodies) listOf(false, true) else listOf(false)) {
            for (method in listOf("GET", "POST")) assertEquals(NetworkFailure.Redirect, assertFailsWith<NetworkException> {
                client.execute(HttpRequest("$base/redirect/rejected?case=$nonce", method,
                    body = if (method == "POST") HttpBody.file(files, "source.bin") else null,
                    rawResponse = raw, redirectPolicy = HttpRedirectPolicy.Reject))
            }.kind)
        }
        client.execute(HttpRequest("$base/redirect/followed?case=$nonce")).use { assertEquals(200, it.status) }
        client.execute(HttpRequest("$base/not-modified?case=$nonce", redirectPolicy = HttpRedirectPolicy.Reject)).use { assertEquals(304, it.status) }
    }
    suspend fun earlyPeerCloseDuringUploadDoesNotKillTheHostOrLeakTheOnlySlot() = scenario { client, files, _ ->
        files.openWrite("broken.bin").use { output ->
            val chunk = ByteArray(64 * 1024) { (it % 239).toByte() }
            repeat(32) { output.writeAt(it * chunk.size.toLong(), chunk) }
        }
        repeat(8) {
            assertFailsWith<NetworkException> {
                client.execute(HttpRequest("$base/early-upload-close?case=$nonce", "POST", body = HttpBody.file(files, "broken.bin")))
            }
            client.execute(HttpRequest("$base/bytes")).use { response ->
                assertEquals(300017, response.body.readByteArray(400000).size)
            }
        }
    }
}
