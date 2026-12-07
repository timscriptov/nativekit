@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.net

import kotlinx.cinterop.*
import kotlinx.serialization.json.*

internal data class NativeWebSocketHead(val protocol: String?, val headers: HttpHeaders)
internal data class NativeWebSocketMessageInfo(val kind: Int, val length: Int)
internal class NativeWebSocketAbi(private val net: NativeNetAbi) {
    private val startFn = net.symbol<CFunction<(ULong, CPointer<ByteVar>, ULong) -> Long>>("nk_net_ws_start")
    private val stateFn = net.symbol<CFunction<(ULong) -> Long>>("nk_net_ws_state")
    private val headFn = net.symbol<CFunction<(ULong, CPointer<ByteVar>?, ULong) -> Long>>("nk_net_ws_head_copy_json")
    private val infoFn = net.symbol<CFunction<(ULong, CPointer<ByteVar>?, ULong) -> Long>>("nk_net_ws_message_info_copy_json")
    private val readFn = net.symbol<CFunction<(ULong, CPointer<ByteVar>?, ULong) -> Long>>("nk_net_ws_message_read")
    private val sendFn = net.symbol<CFunction<(ULong, UInt, CPointer<ByteVar>?, ULong) -> Long>>("nk_net_ws_send_start")
    private val sentFn = net.symbol<CFunction<(ULong) -> Long>>("nk_net_ws_send_finished")
    private val closeFn = net.symbol<CFunction<(ULong, UInt, CPointer<ByteVar>?, ULong) -> Long>>("nk_net_ws_close")
    private val abortFn = net.symbol<CFunction<(ULong) -> Long>>("nk_net_ws_abort")
    private val closeInfoFn = net.symbol<CFunction<(ULong, CPointer<ByteVar>?, ULong) -> Long>>("nk_net_ws_close_info_copy_json")
    private val finishedFn = net.symbol<CFunction<(ULong) -> Long>>("nk_net_ws_finished")
    private val releaseFn = net.symbol<CFunction<(ULong) -> Long>>("nk_net_ws_release")

    fun start(client: ULong, request: WebSocketRequest, options: WebSocketOptions): ULong {
        val bytes = buildJsonObject {
            put("url", request.url)
            putJsonArray("headers") { request.headers.entries.forEach { (k, v) -> add(buildJsonArray { add(k); add(v) }) } }
            putJsonArray("protocols") { request.protocols.forEach { add(it) } }
            put("openTimeoutMs", options.openTimeoutMillis); put("writeTimeoutMs", options.writeTimeoutMillis)
            put("closeTimeoutMs", options.closeTimeoutMillis); put("maximumMessageBytes", options.maximumMessageBytes)
            put("maximumQueuedMessages", options.maximumQueuedMessages)
        }.toString().encodeToByteArray()
        return bytes.usePinned { net.checked(startFn(client, it.addressOf(0), bytes.size.toULong())) }.also { check(it > 0) }.toULong()
    }
    fun state(id: ULong): WebSocketState = when (net.checked(stateFn(id)).toInt()) {
        0 -> WebSocketState.Connecting
        1 -> WebSocketState.Open
        2 -> WebSocketState.Closing
        3 -> WebSocketState.Closed
        4 -> WebSocketState.Failed
        else -> error("Invalid native WebSocket state")
    }
    fun head(id: ULong): NativeWebSocketHead? = net.json { p, n -> headFn(id, p, n) }?.let {
        val value = Json.parseToJsonElement(it).jsonObject
        NativeWebSocketHead(value["protocol"]?.jsonPrimitive?.contentOrNull,
            HttpHeaders(value.getValue("headers").jsonArray.map { it.jsonArray.let { pair -> pair[0].jsonPrimitive.content to pair[1].jsonPrimitive.content } }))
    }
    fun messageInfo(id: ULong): NativeWebSocketMessageInfo? = net.json { p, n -> infoFn(id, p, n) }?.let {
        val value = Json.parseToJsonElement(it).jsonObject
        val kind = value.getValue("kind").jsonPrimitive.int
        val length = value.getValue("length").jsonPrimitive.int
        check(kind in 1..2 && length in 0..16 * 1024 * 1024) { "Invalid native WebSocket message" }
        NativeWebSocketMessageInfo(kind, length)
    }
    fun read(id: ULong, length: Int): ByteArray = ByteArray(length).also { bytes ->
        val count = if (bytes.isEmpty()) net.checked(readFn(id, null, 0u))
            else bytes.usePinned { net.checked(readFn(id, it.addressOf(0), bytes.size.toULong())) }
        check(count == length.toLong()) { "Native WebSocket frame changed during copy" }
    }
    fun send(id: ULong, kind: Int, bytes: ByteArray): Boolean {
        val result = if (bytes.isEmpty()) net.checked(sendFn(id, kind.toUInt(), null, 0u))
            else bytes.usePinned { net.checked(sendFn(id, kind.toUInt(), it.addressOf(0), bytes.size.toULong())) }
        check(result == 0L || result == -1L)
        return result == 0L
    }
    fun sent(id: ULong): Boolean = net.checked(sentFn(id)) == 1L
    fun close(id: ULong, code: Int, reason: String) {
        val bytes = reason.encodeToByteArray()
        val result = if (bytes.isEmpty()) net.checked(closeFn(id, code.toUInt(), null, 0u))
            else bytes.usePinned { net.checked(closeFn(id, code.toUInt(), it.addressOf(0), bytes.size.toULong())) }
        check(result == 0L)
    }
    fun abort(id: ULong) { check(net.checked(abortFn(id)) == 0L) }
    fun closeInfo(id: ULong): WebSocketCloseInfo? = net.json { p, n -> closeInfoFn(id, p, n) }?.let {
        val value = Json.parseToJsonElement(it).jsonObject
        WebSocketCloseInfo(value.getValue("code").jsonPrimitive.int, value.getValue("reason").jsonPrimitive.content,
            value.getValue("wasClean").jsonPrimitive.boolean)
    }
    fun finished(id: ULong): Boolean = net.checked(finishedFn(id)) == 1L
    fun release(id: ULong): Boolean = net.checked(releaseFn(id)) == 0L
}
