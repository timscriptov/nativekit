@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.net

import kotlinx.cinterop.*
import kotlinx.serialization.json.*

internal typealias NetWake = CPointer<CFunction<(COpaquePointer?) -> Unit>>
internal class NativeNetAbi(val library: NetLibrary) {
    internal inline fun <reified T : CPointed> symbol(name: String): CPointer<T> = library.symbol(name).reinterpret()
    val sockets: NativeWebSocketAbi by lazy { NativeWebSocketAbi(this) }
    val raw: NativeSocketAbi by lazy { NativeSocketAbi(this) }
    private val versionFn = symbol<CFunction<() -> UInt>>("nk_net_abi_version")
    private val errorCopyFn = symbol<CFunction<(CPointer<ByteVar>?, ULong) -> Long>>("nk_net_error_copy_json")
    private val createFn = symbol<CFunction<(CPointer<ByteVar>, ULong) -> Long>>("nk_net_client_create")
    private val stateFn = symbol<CFunction<(ULong) -> Long>>("nk_net_client_state")
    private val wakeFn = symbol<CFunction<(ULong, NetWake?, COpaquePointer?) -> Long>>("nk_net_client_set_waker")
    private val clientErrorFn = symbol<CFunction<(ULong, CPointer<ByteVar>?, ULong) -> Long>>("nk_net_client_error_copy_json")
    private val closeFn = symbol<CFunction<(ULong) -> Long>>("nk_net_client_close")
    private val releaseFn = symbol<CFunction<(ULong) -> Long>>("nk_net_client_release")
    private val startFn = symbol<CFunction<(ULong, CPointer<ByteVar>, ULong) -> Long>>("nk_net_http_start")
    private val headFn = symbol<CFunction<(ULong, CPointer<ByteVar>?, ULong) -> Long>>("nk_net_http_head_copy_json")
    private val readFn = symbol<CFunction<(ULong, CPointer<ByteVar>?, ULong) -> Long>>("nk_net_http_read")
    private val writeFn = symbol<CFunction<(ULong, CPointer<ByteVar>?, ULong) -> Long>>("nk_net_http_write")
    private val finishFn = symbol<CFunction<(ULong) -> Long>>("nk_net_http_finish_upload")
    private val cancelFn = symbol<CFunction<(ULong) -> Long>>("nk_net_http_cancel")
    private val finishedFn = symbol<CFunction<(ULong) -> Long>>("nk_net_http_finished")
    private val dropFn = symbol<CFunction<(ULong) -> Long>>("nk_net_http_release")
    init { check(versionFn() == 1u) { "Unsupported network ABI" } }
    internal fun checked(value: Long): Long { if (value == -2L) throw failure(); check(value >= -1); return value }
    internal fun json(copy: (CPointer<ByteVar>?, ULong) -> Long): String? {
        val length = checked(copy(null, 0u))
        if (length == 0L) return null
        check(length in 1..64L * 1024) { "Invalid network metadata size" }
        val bytes = ByteArray(length.toInt())
        val actual = bytes.usePinned { checked(copy(it.addressOf(0), bytes.size.toULong())) }
        check(actual == length) { "Network metadata changed during copy" }
        return bytes.decodeToString(throwOnInvalidSequence = true)
    }
    private fun failure(): NetworkException {
        val length = errorCopyFn(null, 0u)
        if (length !in 1..64L * 1024) return NetworkException(NetworkFailure.Internal, "Native network operation failed")
        val bytes = ByteArray(length.toInt())
        if (bytes.usePinned { errorCopyFn(it.addressOf(0), bytes.size.toULong()) } != length)
            return NetworkException(NetworkFailure.Internal, "Cannot copy native network error")
        return nativeFailure(bytes.decodeToString())
    }
    fun create(options: HttpClientOptions): ULong {
        val encoded = buildJsonObject {
            put("connectTimeoutMs", options.connectTimeoutMillis ?: 15_000)
            put("headerTimeoutMs", options.headersTimeoutMillis?.let(::JsonPrimitive) ?: JsonNull)
            put("readTimeoutMs", options.readTimeoutMillis)
            put("callTimeoutMs", options.callTimeoutMillis?.let(::JsonPrimitive) ?: JsonNull)
            put("maximumCalls", options.maximumOpenResponses); put("maximumRedirects", options.maximumRedirects ?: 10)
            put("systemProxy", options.systemProxy); put("proxy", options.proxyUrl?.let(::JsonPrimitive) ?: JsonNull)
            putJsonArray("additionalRootPem") { options.additionalTlsRootsPem.forEach { add(it) } }
        }.toString().encodeToByteArray()
        return encoded.usePinned { checked(createFn(it.addressOf(0), encoded.size.toULong())) }.also { check(it > 0) }.toULong()
    }
    fun state(id: ULong): Int = checked(stateFn(id)).toInt()
    fun setWake(id: ULong, function: NetWake, data: COpaquePointer) { check(checked(wakeFn(id, function, data)) == 0L) }
    fun clientFailure(id: ULong): NetworkException = json { p, n -> clientErrorFn(id, p, n) }?.let(::nativeFailure)
        ?: NetworkException(NetworkFailure.Internal, "Network runtime failed to start")
    fun close(id: ULong): Boolean = checked(closeFn(id)) == 0L
    fun release(id: ULong): Boolean = checked(releaseFn(id)) == 0L
    fun start(id: ULong, request: HttpRequest, length: Long?): ULong {
        val encoded = buildJsonObject {
            put("method", request.method); put("url", request.url); put("hasBody", request.body != null)
            put("contentLength", length?.let(::JsonPrimitive) ?: JsonNull); put("rawResponse", request.rawResponse)
            put("rejectRedirects", request.redirectPolicy == HttpRedirectPolicy.Reject)
            putJsonArray("headers") { request.headers.entries.forEach { (k, v) -> add(buildJsonArray { add(k); add(v) }) } }
        }.toString().encodeToByteArray()
        return encoded.usePinned { checked(startFn(id, it.addressOf(0), encoded.size.toULong())) }.also { check(it > 0) }.toULong()
    }
    fun head(id: ULong): NativeHead? = json { p, n -> headFn(id, p, n) }?.let { text ->
        val value = Json.parseToJsonElement(text).jsonObject
        NativeHead(value.getValue("status").jsonPrimitive.int, value.getValue("url").jsonPrimitive.content,
            HttpHeaders(value.getValue("headers").jsonArray.map { it.jsonArray.let { pair -> pair[0].jsonPrimitive.content to pair[1].jsonPrimitive.content } }))
    }
    fun read(id: ULong, bytes: ByteArray, offset: Int, length: Int): Long = bytes.usePinned {
        checked(readFn(id, it.addressOf(offset), length.toULong()))
    }
    fun write(id: ULong, bytes: ByteArray, offset: Int, length: Int): Long = bytes.usePinned {
        checked(writeFn(id, it.addressOf(offset), length.toULong()))
    }
    fun finish(id: ULong) { check(checked(finishFn(id)) == 0L) }
    fun cancel(id: ULong) { check(checked(cancelFn(id)) == 0L) }
    fun finished(id: ULong): Boolean = checked(finishedFn(id)) == 1L
    fun drop(id: ULong): Boolean = checked(dropFn(id)) == 0L
}
internal data class NativeHead(val status: Int, val url: String, val headers: HttpHeaders)
private fun nativeFailure(text: String): NetworkException {
    return try {
        val value = Json.parseToJsonElement(text).jsonObject
        val code = value.getValue("kind").jsonPrimitive.content
        NetworkException(NetworkFailure.entries.firstOrNull { it.name.equals(code, true) } ?: NetworkFailure.Internal,
            value.getValue("message").jsonPrimitive.content, httpStatus = value["httpStatus"]?.jsonPrimitive?.intOrNull)
    } catch (error: Exception) { NetworkException(NetworkFailure.Internal, "Invalid native network error", error) }
}
