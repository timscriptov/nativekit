@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.net

import com.mcal.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.js.*
import kotlin.test.*

private fun fixtureUrl(): String = js("globalThis.__karma__.config.nativekitHttpUrl")
private fun recordCompleted(base: String): Promise<JsAny?> = js("fetch(base+'/completed',{method:'POST',body:'passed'}).then(response=>{if(response.status!==201)throw new Error('Cannot record test completion');return null;})")

class BrowserHttpClientTest {
    private fun url(path: String) = fixtureUrl() + path
    private suspend fun bounded(block: suspend CoroutineScope.() -> Unit) = withContext(Dispatchers.Default) {
        withTimeout(15_000) { block(); recordCompleted(fixtureUrl()).await() }
    }
    @Test fun nonAsciiByteStringHeaderRoundTripsAsExactBytes() = runTest { bounded {
        val client = HttpClient.open()
        val raw = "caf\u00c3\u00a9-\u00e4\u00bd\u00a0"
        try {
            client.execute(HttpRequest(url("/header-echo"), headers = HttpHeaders().plusUtf8("X-Wire-Echo", "café-你"))).use {
                assertContentEquals(byteArrayOf(99, 97, 102, -61, -87, 45, -28, -67, -96), it.body.readByteArray(100))
                assertEquals(raw, it.headers["X-Header-Echo"])
                assertEquals("café-你", it.headers.getUtf8("X-Header-Echo"))
                assertContentEquals(byteArrayOf(-61, 40), headerValueBytes(checkNotNull(it.headers["X-Header-Invalid"])))
                assertFailsWith<HttpHeaderEncodingException> { it.headers.getUtf8("X-Header-Invalid") }
            }
            client.execute(HttpRequest(url("/header-echo"), headers = HttpHeaders().plus("X-Wire-Echo", "\u00e9"))).use {
                assertContentEquals(byteArrayOf(-23),it.body.readByteArray(100))
                assertEquals("\u00e9",it.headers["X-Header-Echo"])
                assertFailsWith<HttpHeaderEncodingException> { it.headers.getUtf8("X-Header-Echo") }
            }
        } finally { client.closeAndJoin() }
    } }
    @Test fun defaultFactoryStreamsResponsesAndRetiresClosedCalls() = runTest { bounded {
        val client = HttpClient.open(HttpClientOptions(maximumOpenResponses = 1))
        try {
            assertFalse(client.capabilities.rawResponseBodies)
            repeat(3) {
                client.execute(HttpRequest(url("/bytes"))).use { response ->
                    assertEquals(200, response.status)
                    assertEquals("one, two", response.headers["x-repeat"])
                    val bytes = response.body.readByteArray(400000)
                    assertContentEquals(ByteArray(300017) { (it % 251).toByte() }, bytes)
                }
            }
        } finally { client.closeAndJoin() }
        client.closeAndJoin()
    } }
    @Test fun byteAndSourceUploadsHaveTheSameCommonApi() = runTest { bounded {
        val client = HttpClient.open()
        try {
            val payload = ByteArray(150003) { (it % 239).toByte() }
            var closes = 0
            val source = HttpBody.stream {
                val delegate = ByteArraySource(payload)
                object : Source by delegate { override suspend fun close() { closes++; delegate.close() } }
            }
            for (body in listOf(HttpBody.bytes(payload), source)) {
                client.execute(HttpRequest(url("/echo"), "POST", body = body)).use {
                    assertEquals(201, it.status); assertContentEquals(payload, it.body.readByteArray(200000))
                }
            }
            assertEquals(1, closes)
        } finally { client.closeAndJoin() }
    } }
    @Test fun fileUploadsDoNotUseTheWasmBufferBudget() = runTest { bounded {
        val files = FileSystem.applicationData("nativekit.net.browser-conformance")
        val payload = ByteArray(123001) { (it % 197).toByte() }
        files.openWrite("upload.bin").use { it.writeAt(0, payload) }
        val client = HttpClient.open(HttpClientOptions(maximumBufferedUploadBytes = 1))
        try {
            client.execute(HttpRequest(url("/echo"), "POST", body = HttpBody.file(files, "upload.bin"))).use {
                assertContentEquals(payload, it.body.readByteArray(200000))
            }
        } finally { client.closeAndJoin(); files.delete("upload.bin") }
    } }
    @Test fun cancellingBeforeHeadersReleasesCapacity() = runTest { bounded {
        val client = HttpClient.open(HttpClientOptions(maximumOpenResponses = 1))
        try {
            assertFailsWith<TimeoutCancellationException> { withTimeout(60) { client.execute(HttpRequest(url("/headers-slow"), headers = HttpHeaders().plusUtf8("X-Wire-Echo", "你好"))) } }
            client.execute(HttpRequest(url("/bytes"))).use { assertEquals(300017, it.body.readByteArray(400000).size) }
        } finally { client.closeAndJoin() }
    } }
    @Test fun closingTheClientUnblocksAnActiveRead() = runTest { bounded {
        val client = HttpClient.open()
        val response = client.execute(HttpRequest(url("/body-slow")))
        val reading = async { runCatching { response.body.readByteArray(200000) }.exceptionOrNull() }
        delay(30); client.closeAndJoin()
        assertIs<NetworkException>(reading.await())
        response.close(); client.closeAndJoin()
    } }
    @Test fun headerAndReadDeadlinesReportTimeouts() = runTest { bounded {
        val headers = HttpClient.open(HttpClientOptions(headersTimeoutMillis = 40))
        try { assertEquals(NetworkFailure.Timeout, assertFailsWith<NetworkException> { headers.execute(HttpRequest(url("/headers-slow"))) }.kind) }
        finally { headers.closeAndJoin() }
        val body = HttpClient.open(HttpClientOptions(readTimeoutMillis = 40))
        try {
            body.execute(HttpRequest(url("/body-slow"))).use {
                assertEquals(NetworkFailure.Timeout, assertFailsWith<NetworkException> { it.body.readByteArray(200000) }.kind)
            }
        } finally { body.closeAndJoin() }
    } }
    @Test fun totalDeadlineAlsoAppliesWhileTheReaderIsIdle() = runTest { bounded {
        val client = HttpClient.open(HttpClientOptions(callTimeoutMillis = 60))
        try {
            client.execute(HttpRequest(url("/body-slow"))).use {
                delay(120)
                assertEquals(NetworkFailure.Timeout, assertFailsWith<NetworkException> { it.body.readByteArray(200000) }.kind)
            }
        } finally { client.closeAndJoin() }
    } }
    @Test fun oversizedSourcesCloseAndReleaseCapacity() = runTest { bounded {
        var closes = 0
        val client = HttpClient.open(HttpClientOptions(maximumBufferedUploadBytes = 2, maximumOpenResponses = 1))
        try {
            val body = HttpBody.stream {
                val delegate = ByteArraySource(ByteArray(3))
                object : Source by delegate { override suspend fun close() { closes++; delegate.close() } }
            }
            assertFailsWith<IoLimitException> { client.execute(HttpRequest(url("/echo"), "POST", body = body)) }
            assertEquals(1, closes)
            client.execute(HttpRequest(url("/bytes"))).close()
        } finally { client.closeAndJoin() }
    } }
    @Test fun browserPoliciesAreExplicitBeforeOpeningTheUploadSource() = runTest { bounded {
        assertEquals(NetworkFailure.Unsupported, assertFailsWith<NetworkException> { HttpClient.open(HttpClientOptions(systemProxy = false)) }.kind)
        assertEquals(NetworkFailure.Unsupported, assertFailsWith<NetworkException> { HttpClient.open(HttpClientOptions(connectTimeoutMillis = 100)) }.kind)
        var opened = 0
        val body = HttpBody.stream { opened++; ByteArraySource(ByteArray(0)) }
        val client = HttpClient.open()
        try {
            assertEquals(NetworkFailure.Unsupported, assertFailsWith<NetworkException> {
                client.execute(HttpRequest(url("/echo"), "POST", headers = HttpHeaders(listOf("Cookie" to "secret=value")), body = body))
            }.kind)
            assertEquals(NetworkFailure.Unsupported, assertFailsWith<NetworkException> { client.execute(HttpRequest(url("/bytes"), rawResponse = true)) }.kind)
            assertEquals(0, opened)
        } finally { client.closeAndJoin() }
    } }
    @Test fun cancelledReadDoesNotConsumeDataBehindTheCallersBack() = runTest { bounded {
        val client = HttpClient.open(HttpClientOptions(maximumOpenResponses = 1))
        try {
            val response = client.execute(HttpRequest(url("/body-slow")))
            assertFailsWith<TimeoutCancellationException> { withTimeout(60) { response.body.readByteArray(200000) } }
            assertEquals(NetworkFailure.Closed, assertFailsWith<NetworkException> { response.body.read(ByteArray(1)) }.kind)
            response.close()
            client.execute(HttpRequest(url("/bytes"))).close()
        } finally { client.closeAndJoin() }
    } }
}
