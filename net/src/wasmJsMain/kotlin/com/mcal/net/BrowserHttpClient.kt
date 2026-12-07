@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.net

import com.mcal.io.*
import kotlin.js.*
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import org.khronos.webgl.*

internal actual suspend fun openPlatformHttpClient(options: HttpClientOptions): HttpClient {
    fun unsupported(message: String): Nothing = throw NetworkException(NetworkFailure.Unsupported, message)
    if (!fetchAvailable()) unsupported("Fetch and AbortController are unavailable")
    if (options.connectTimeoutMillis != null) unsupported("The browser controls connection timeouts")
    if (options.maximumRedirects != null) unsupported("The browser controls redirect limits")
    if (options.additionalTlsRootsPem.isNotEmpty()) unsupported("The browser controls trusted TLS certificates")
    if (options.proxyUrl != null || !options.systemProxy) unsupported("The browser controls proxy configuration")
    return BrowserHttpClient(options)
}

internal class BrowserHttpClient(val options: HttpClientOptions) : HttpClient {
    override val capabilities = HttpCapabilities(false, false, false, false, false, false)
    override val webSocketCapabilities = WebSocketCapabilities(false, false, false, false)
    val lifetime = ClientLifetime(options.maximumOpenResponses)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    override suspend fun execute(request: HttpRequest): HttpResponse = runRequest(lifetime, scope) { lease ->
        validateBrowserRequest(request)
        var call: BrowserCall? = null
        try {
            val payload = request.body?.prepare()?.let { prepared ->
                prepared.source.use {
                    val blob = prepared.file?.let { BrowserFiles.snapshotBlob(it) }
                    if (blob != null) uploadBlobRange(blob, prepared.fileOffset.toDouble(), checkNotNull(prepared.length).toDouble()) else {
                        if (prepared.length?.let { it > options.maximumBufferedUploadBytes } == true)
                            throw NetworkException(NetworkFailure.Limit, "Upload exceeds the browser buffering limit; use HttpBody.file for large files")
                        val bytes = it.readByteArray(options.maximumBufferedUploadBytes)
                        if (prepared.length != null && prepared.length != bytes.size.toLong())
                            throw NetworkException(NetworkFailure.InvalidRequest, "Upload does not match its declared length")
                        Int8Array(bytes.size).also { target -> bytes.forEachIndexed { index, value -> target[index] = value } }
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            val headers = buildJsonArray { request.headers.entries.forEach { (k, v) -> add(buildJsonArray { add(k); add(v) }) } }.toString()
            call = lifetime.create {
                BrowserCall(this, fetchExchange(request.url, request.method, headers, payload, request.redirectPolicy == HttpRedirectPolicy.Reject,
                    options.headersTimeoutMillis?.toDouble() ?: 0.0, options.readTimeoutMillis.toDouble(),
                    options.callTimeoutMillis?.toDouble() ?: 0.0), lease)
            }
            call.response()
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                try { call?.close() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
            }
            throw error
        }
    }
    override suspend fun webSocket(request: WebSocketRequest, options: WebSocketOptions): WebSocket = runRequest(lifetime, scope) { lease ->
        if (request.headers.entries.isNotEmpty()) throw NetworkException(NetworkFailure.Unsupported, "Browsers do not permit custom WebSocket headers")
        if (!browserWebSocketAvailable()) throw NetworkException(NetworkFailure.Unsupported, "Browser WebSocket is unavailable")
        var socket: BrowserWebSocket? = null
        try {
            socket = lifetime.create { BrowserWebSocket(this, request, options, lease) }
            socket.awaitOpen()
            socket
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                try { socket?.abortAndJoin() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
            }
            throw error
        }
    }
    override suspend fun closeAndJoin() = lifetime.close(before = { scope.cancel() }) { scope.coroutineContext[Job]?.join() }
}

// The generated DOM declaration narrows Blob.slice to Int. JavaScript Blob offsets are
// doubles; keep SDK file regions above 2 GiB intact without going through that declaration.
private fun uploadBlobRange(blob: JsAny, offset: Double, length: Double): JsAny = js("blob.slice(offset,offset+length)")

private class BrowserCall(private val client: BrowserHttpClient, private val exchange: FetchExchange,
    private val lease: ResponseLease) : Source, HttpCallResource {
    private val completion = atomic<CompletableDeferred<Unit>?>(null)
    private val lock = Mutex()
    private var chunk: Int8Array? = null
    private var offset = 0
    private var ended = false
    suspend fun response(): HttpResponse {
        val head = exchange.head().await()
        if (head.error != null) throw browserFailure(head.kind, head.error)
        val headers = Json.parseToJsonElement(head.headers).jsonArray.map { it.jsonArray.let { pair -> pair[0].jsonPrimitive.content to pair[1].jsonPrimitive.content } }
        return HttpResponse(head.status, head.url, HttpHeaders(headers), this)
    }
    override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int {
        require(offset >= 0 && length >= 0 && offset <= destination.size && length <= destination.size - offset)
        try {
            return lock.withLock {
                if (completion.value != null) throw closed()
                if (length == 0) return@withLock 0
                while (true) {
                    currentCoroutineContext().ensureActive()
                    if (completion.value != null) throw closed()
                    chunk?.let { bytes ->
                        val count = minOf(length, bytes.length - this.offset)
                        repeat(count) { destination[offset + it] = bytes[this.offset + it] }
                        this.offset += count
                        if (this.offset == bytes.length) { chunk = null; this.offset = 0 }
                        return@withLock count
                    }
                    if (ended) return@withLock -1
                    val next = exchange.read().await()
                    if (next.error != null) throw browserFailure(next.kind, next.error)
                    ended = next.done
                    chunk = next.bytes?.takeIf { it.length != 0 }
                }
                @Suppress("UNREACHABLE_CODE") -1
            }
        } catch (error: CancellationException) {
            // A cancelled Promise await must not leave a read consuming the next chunk.
            withContext(NonCancellable) { try { close() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) } }
            throw error
        }
    }
    override suspend fun closeAndJoin() { close() }
    override suspend fun close() = withContext(NonCancellable) {
        val created = CompletableDeferred<Unit>()
        if (!completion.compareAndSet(null, created)) { checkNotNull(completion.value).await(); return@withContext }
        try {
            // Abort before waiting for a reader that may be suspended inside the lock.
            val pending = exchange.close()
            lock.withLock { pending.await(); chunk = null; ended = true }
            created.complete(Unit)
        } catch (error: Throwable) { created.completeExceptionally(error) }
        finally { client.lifetime.retire(this@BrowserCall); lease.release() }
        created.await()
    }
}
private fun browserFailure(kind: String?, message: String?): NetworkException = NetworkException(
    NetworkFailure.entries.firstOrNull { it.name == kind } ?: NetworkFailure.Transport, message ?: "Browser HTTP operation failed")

private fun validateBrowserRequest(request: HttpRequest) {
    if (request.rawResponse) throw NetworkException(NetworkFailure.Unsupported, "The browser decodes HTTP response bodies")
    val method = request.method.uppercase()
    if (method in setOf("CONNECT", "TRACE", "TRACK") || request.body != null && method in setOf("GET", "HEAD"))
        throw NetworkException(NetworkFailure.InvalidRequest, "The browser does not permit this HTTP method/body combination")
    val forbidden = setOf("accept-charset", "accept-encoding", "access-control-request-headers", "access-control-request-method",
        "connection", "cookie", "cookie2", "date", "dnt", "expect", "host", "keep-alive", "origin", "permissions-policy",
        "referer", "te", "trailer", "upgrade", "via")
    for ((name, value) in request.headers.entries) {
        val key = name.lowercase()
        if (key in forbidden || key.startsWith("proxy-") || key.startsWith("sec-") ||
            key in setOf("x-http-method", "x-http-method-override", "x-method-override") &&
            value.split(',').any { it.trim().uppercase() in setOf("CONNECT", "TRACE", "TRACK") })
            throw NetworkException(NetworkFailure.Unsupported, "HTTP header is controlled by the browser: $name")
    }
}
