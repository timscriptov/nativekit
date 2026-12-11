@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.net

import com.mcal.io.*
import kotlinx.atomicfu.atomic
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import platform.posix.*
import kotlin.test.*

class NativeHttpClientTest {
    private fun environment(name: String): String = checkNotNull(getenv(name)?.toKString()) { "$name is required for conformance" }
    private fun url(path: String) = environment("NATIVEKIT_NET_TEST_URL") + path
    private suspend fun client(options: HttpClientOptions = HttpClientOptions(systemProxy = false)) = HttpClient.open(options)

    private fun assertFreshRuntimeMapped() = memScoped {
        val expected=environment("NATIVEKIT_NET_EXPECTED_RUNTIME")
        val maps=fopen("/proc/self/maps","r") ?: error("Cannot inspect loaded network runtime")
        val buffer=allocArray<ByteVar>(8192);val runtimes=mutableSetOf<String>();var standalone=false
        try { while(fgets(buffer,8192,maps)!=null) {
            val line=buffer.toKString()
            if("libnativekit_net.so" in line)standalone=true
            if("libnativekit_runtime.so" in line) {
                val start=line.indexOf('/');check(start>=0){"Runtime mapping has no absolute path"};runtimes+=line.substring(start).trim()
            }
        } } finally {fclose(maps)}
        assertFalse(standalone,"A standalone network library took precedence over the fresh combined runtime")
        assertEquals(setOf(expected),runtimes,"Mapped combined runtime differs from the verified source build")
    }

    @Test fun nonAsciiByteStringHeaderRoundTripsAsExactBytes() = runBlocking<Unit> {
        val client = client()
        val raw = "caf\u00c3\u00a9-\u00e4\u00bd\u00a0"
        try {
            assertFreshRuntimeMapped()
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
    }

    @Test fun defaultFactoryStreamsARealResponseAndRetiresClosedCalls() = runBlocking {
        val client = client(HttpClientOptions(systemProxy = false, maximumOpenResponses = 1))
        try {
            repeat(3) {
                client.execute(HttpRequest(url("/bytes"))).use { response ->
                    assertEquals(200, response.status)
                    assertEquals(listOf("one", "two"), response.headers.getAll("x-repeat"))
                    val bytes = response.body.readByteArray(400000)
                    assertEquals(300017, bytes.size)
                    bytes.forEachIndexed { index, value -> assertEquals((index % 251).toByte(), value) }
                }
            }
        } finally { client.closeAndJoin() }
        client.closeAndJoin()
    }
    @Test fun byteAndUnknownLengthBodiesUseTheSameApi() = runBlocking {
        val client = client()
        try {
            val payload = ByteArray(150003) { (it % 239).toByte() }
            for (body in listOf(HttpBody.bytes(payload), HttpBody.stream { ByteArraySource(payload) })) {
                client.execute(HttpRequest(url("/echo"), "POST", body = body)).use {
                    assertEquals(201, it.status); assertContentEquals(payload, it.body.readByteArray(200000))
                }
            }
        } finally { client.closeAndJoin() }
    }
    @Test fun fileBodyUsesTheSdkFileSystem() = runBlocking {
        val files = FileSystem.applicationData("nativekit.net.conformance")
        val payload = ByteArray(123001) { (it % 197).toByte() }
        files.openWrite("upload.bin").use { it.writeAt(0, payload) }
        val client = client()
        try {
            client.execute(HttpRequest(url("/echo"), "POST", body = HttpBody.file(files, "upload.bin"))).use {
                assertContentEquals(payload, it.body.readByteArray(200000))
            }
        } finally { client.closeAndJoin(); files.delete("upload.bin") }
    }
    @Test fun cancellationBeforeHeadersReleasesTheOnlyResponseSlot() = runBlocking {
        val client = client(HttpClientOptions(systemProxy = false, maximumOpenResponses = 1))
        try {
            assertFailsWith<TimeoutCancellationException> { withTimeout(60) { client.execute(HttpRequest(url("/headers-slow"), headers = HttpHeaders().plusUtf8("X-Wire-Echo", "你好"))) } }
            client.execute(HttpRequest(url("/bytes"))).use { assertEquals(300017, it.body.readByteArray(400000).size) }
        } finally { client.closeAndJoin() }
    }
    @Test fun closingTheClientUnblocksAnActiveBodyRead() = runBlocking {
        val client = client()
        val response = client.execute(HttpRequest(url("/body-slow")))
        val read = async(Dispatchers.Default) { runCatching { response.body.readByteArray(200000) }.exceptionOrNull() }
        delay(30)
        withTimeout(3000) { client.closeAndJoin() }
        assertIs<NetworkException>(read.await())
        response.close(); client.closeAndJoin()
    }
    @Test fun uploadSourceFailureClosesTheSourceAndReleasesCapacity() = runBlocking {
        val closes = atomic(0)
        val client = client(HttpClientOptions(systemProxy = false, maximumOpenResponses = 1))
        try {
            val body = HttpBody.stream {
                object : Source {
                    override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int { throw IoException("source failed") }
                    override suspend fun close() { closes.incrementAndGet() }
                }
            }
            assertFailsWith<IoException> { client.execute(HttpRequest(url("/echo"), "POST", body = body)) }
            assertEquals(1, closes.value)
            client.execute(HttpRequest(url("/bytes"))).close()
        } finally { client.closeAndJoin() }
    }
    @Test fun incompleteTransferKeepsTheWrittenPrefixAndReportsTransportFailure() = runBlocking {
        val client = client()
        try {
            client.execute(HttpRequest(url("/cut"))).use { response ->
                ByteArraySink(200).use { output ->
                    val error = assertFailsWith<NetworkException> { response.body.copyTo(output) }
                    assertEquals(NetworkFailure.Transport, error.kind); assertContentEquals("abc".encodeToByteArray(), output.snapshot())
                }
            }
        } finally { client.closeAndJoin() }
    }
    @Test fun tlsConfigurationAndFailureCrossTheNativeBoundary() = runBlocking {
        val plain = client()
        val tlsUrl = environment("NATIVEKIT_NET_TEST_TLS_URL") + "/bytes"
        try { assertEquals(NetworkFailure.Tls, assertFailsWith<NetworkException> { plain.execute(HttpRequest(tlsUrl)) }.kind) }
        finally { plain.closeAndJoin() }
        val roots = environment("NATIVEKIT_NET_TEST_CERT")
        val trusted = client(HttpClientOptions(systemProxy = false, additionalTlsRootsPem = listOf(roots)))
        try { trusted.execute(HttpRequest(tlsUrl)).use { assertEquals(300017, it.body.readByteArray(400000).size) } }
        finally { trusted.closeAndJoin() }
    }
}
