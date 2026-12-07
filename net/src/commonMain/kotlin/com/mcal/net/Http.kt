package com.mcal.net

import com.mcal.io.*
import com.mcal.runtime.AsyncCloseable
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

public enum class NetworkFailure { InvalidRequest, Timeout, Tls, Redirect, Connection, Transport, Cancelled, Closed, Limit, Internal, Unsupported }
public class NetworkException(
    public val kind: NetworkFailure,
    message: String,
    cause: Throwable? = null,
    /** Upgrade rejection status when the transport exposes it; browsers hide this value. */
    public val httpStatus: Int? = null,
) : IoException(message, cause)

public class HttpHeaders(entries: List<Pair<String, String>> = emptyList()) {
    public val entries: List<Pair<String, String>> = entries.toList()
    init {
        require(this.entries.sumOf { it.first.length.toLong() + it.second.length } <= 64 * 1024)
        for ((name, value) in this.entries) {
            require(httpToken(name)) { "Invalid HTTP header name" }
            require(value.all { it == '\t' || it.code in 32..255 && it.code != 127 }) { "Invalid HTTP header byte string" }
        }
    }
    public operator fun get(name: String): String? = entries.firstOrNull { it.first.equals(name, true) }?.second
    public fun getAll(name: String): List<String> = entries.filter { it.first.equals(name, true) }.map { it.second }
    public fun plus(name: String, value: String): HttpHeaders = HttpHeaders(entries + (name to value))
}

public data class HttpClientOptions(
    /** Null uses the platform's connection policy; browsers manage this phase. */
    public val connectTimeoutMillis: Long? = null,
    /** Entire wait for response headers, including upload. Null permits long uploads. */
    public val headersTimeoutMillis: Long? = null,
    public val readTimeoutMillis: Long = 60_000,
    public val callTimeoutMillis: Long? = null,
    public val maximumOpenResponses: Int = 32,
    /** Null uses the platform's redirect policy. */
    public val maximumRedirects: Int? = null,
    public val systemProxy: Boolean = true,
    public val proxyUrl: String? = null,
    public val additionalTlsRootsPem: List<String> = emptyList(),
    public val maximumBufferedUploadBytes: Int = 32 * 1024 * 1024,
) {
    init {
        require(connectTimeoutMillis == null || connectTimeoutMillis > 0)
        require(headersTimeoutMillis == null || headersTimeoutMillis > 0)
        require(readTimeoutMillis > 0 && (callTimeoutMillis == null || callTimeoutMillis > 0))
        require(maximumOpenResponses in 1..256 && (maximumRedirects == null || maximumRedirects in 0..32))
        require(maximumBufferedUploadBytes >= 0)
        require(additionalTlsRootsPem.sumOf { it.length.toLong() } <= 1024 * 1024)
    }
}
public data class HttpCapabilities(
    public val rawResponseBodies: Boolean,
    public val connectionTimeoutOverride: Boolean,
    public val redirectLimitOverride: Boolean,
    public val customTlsRoots: Boolean,
    public val customProxy: Boolean,
    public val streamingUpload: Boolean,
)

/** A new source is opened for each execution. The client closes sources returned by the factory. */
public abstract class HttpBody internal constructor() {
    internal abstract suspend fun prepare(): PreparedBody
    public companion object {
        public fun bytes(bytes: ByteArray): HttpBody {
            val data = bytes.copyOf()
            return object : HttpBody() { override suspend fun prepare() = PreparedBody(ByteArraySource(data), data.size.toLong()) }
        }
        public fun text(value: String): HttpBody = bytes(value.encodeToByteArray())
        public fun stream(contentLength: Long? = null, open: suspend () -> Source): HttpBody {
            require(contentLength == null || contentLength >= 0)
            return object : HttpBody() { override suspend fun prepare() = PreparedBody(open(), contentLength) }
        }
        public fun file(files: FileSystem, path: String): HttpBody = object : HttpBody() {
            override suspend fun prepare(): PreparedBody {
                val file = files.openRead(path)
                try { return PreparedBody(file.source(), file.size(), file) }
                catch (error: Throwable) {
                    withContext(NonCancellable) { try { file.close() } catch (close: Throwable) { error.addSuppressed(close) } }
                    throw error
                }
            }
        }
        /**
         * A bounded region of a borrowed file. Each execution has its own cursor; the caller
         * keeps [source] open and its contents stable until all executions finish.
         * Neither success, failure nor cancellation closes the borrowed file.
         */
        public fun range(source: RandomAccessSource, offset: Long, length: Long): HttpBody {
            require(offset >= 0 && length >= 0 && length <= Long.MAX_VALUE - offset)
            return object : HttpBody() {
                override suspend fun prepare(): PreparedBody {
                    val size = source.size()
                    require(offset <= size && length <= size - offset) { "Upload range exceeds the source size" }
                    return PreparedBody(source.source(offset, closeUnderlying = false, length = length), length, source, offset)
                }
            }
        }
    }
}
internal class PreparedBody(val source: Source, val length: Long?, val file: RandomAccessSource? = null, val fileOffset: Long = 0)

/** Reject never forwards a request to a redirect target, on Native and in browsers. */
public enum class HttpRedirectPolicy { Follow, Reject }

public data class HttpRequest(
    public val url: String,
    public val method: String = "GET",
    public val headers: HttpHeaders = HttpHeaders(),
    public val body: HttpBody? = null,
    public val rawResponse: Boolean = false,
    public val redirectPolicy: HttpRedirectPolicy = HttpRedirectPolicy.Follow,
) {
    init {
        require(httpToken(method)) { "Invalid HTTP method" }
        require(url.length <= 32 * 1024 && url.none { it.code <= 32 || it.code == 127 }) { "Invalid HTTP URL" }
        val scheme = url.substringBefore("://", "").lowercase()
        require(scheme == "http" || scheme == "https") { "HTTP requires an absolute http or https URL" }
        val authority = url.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
        require(authority.isNotEmpty() && '@' !in authority) { "HTTP URL must contain a host without credentials" }
        require(headers.entries.none { it.first.equals("content-length", true) || it.first.equals("transfer-encoding", true) }) { "Body framing is controlled by HttpBody" }
    }
}

/** Close the response after consuming its body, including on failure or cancellation. */
public class HttpResponse internal constructor(
    public val status: Int,
    public val url: String,
    public val headers: HttpHeaders,
    public val body: Source,
) : IoResource {
    override suspend fun close() { body.close() }
}

/** Owns active requests and responses. closeAndJoin cancels them and awaits driver cleanup. */
public interface HttpClient : AsyncCloseable {
    public val capabilities: HttpCapabilities
    public val webSocketCapabilities: WebSocketCapabilities
    public suspend fun execute(request: HttpRequest): HttpResponse
    public suspend fun webSocket(request: WebSocketRequest, options: WebSocketOptions = WebSocketOptions()): WebSocket
    public companion object {
        public suspend fun open(options: HttpClientOptions = HttpClientOptions()): HttpClient =
            openPlatformHttpClient(options.copy(additionalTlsRootsPem = options.additionalTlsRootsPem.toList()))
    }
}
internal expect suspend fun openPlatformHttpClient(options: HttpClientOptions): HttpClient
internal fun httpToken(value: String): Boolean = value.isNotEmpty() && value.all {
    it.code in 33..126 && (it.isLetterOrDigit() || it in "!#$%&'*+-.^_`|~")
}
internal fun closed(): NetworkException = NetworkException(NetworkFailure.Closed, "HTTP resource is closed")
