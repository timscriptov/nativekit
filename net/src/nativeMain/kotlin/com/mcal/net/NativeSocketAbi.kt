@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.net

import kotlinx.cinterop.*
import kotlinx.serialization.json.*

internal data class NativeSocketHead(val kind: String, val local: SocketAddress, val peer: SocketAddress?)
internal data class NativeDatagramInfo(val peer: SocketAddress, val length: Int, val originalLength: Int, val truncated: Boolean)
internal class NativeSocketAbi(private val net: NativeNetAbi) {
    private val openFn = net.symbol<CFunction<(ULong, CPointer<ByteVar>, ULong) -> Long>>("nk_net_socket_open")
    private val headFn = net.symbol<CFunction<(ULong, CPointer<ByteVar>?, ULong) -> Long>>("nk_net_socket_head_copy_json")
    private val cancelFn = net.symbol<CFunction<(ULong) -> Long>>("nk_net_socket_cancel")
    private val finishedFn = net.symbol<CFunction<(ULong) -> Long>>("nk_net_socket_finished")
    private val releaseFn = net.symbol<CFunction<(ULong) -> Long>>("nk_net_socket_release")
    private val acceptFn = net.symbol<CFunction<(ULong) -> Long>>("nk_net_tcp_accept")
    private val readFn = net.symbol<CFunction<(ULong, CPointer<ByteVar>?, ULong) -> Long>>("nk_net_tcp_read")
    private val writeFn = net.symbol<CFunction<(ULong, CPointer<ByteVar>?, ULong) -> Long>>("nk_net_tcp_write")
    private val sentFn = net.symbol<CFunction<(ULong) -> Long>>("nk_net_socket_write_finished")
    private val shutdownFn = net.symbol<CFunction<(ULong) -> Long>>("nk_net_tcp_shutdown_output")
    private val udpSendFn = net.symbol<CFunction<(ULong, CPointer<ByteVar>, ULong, CPointer<ByteVar>?, ULong) -> Long>>("nk_net_udp_send")
    private val udpInfoFn = net.symbol<CFunction<(ULong, CPointer<ByteVar>?, ULong) -> Long>>("nk_net_udp_message_info_copy_json")
    private val udpReadFn = net.symbol<CFunction<(ULong, CPointer<ByteVar>?, ULong) -> Long>>("nk_net_udp_message_read")
    fun open(client: ULong, request: String): ULong {
        val bytes = request.encodeToByteArray()
        return bytes.usePinned { net.checked(openFn(client, it.addressOf(0), bytes.size.toULong())) }.also { check(it > 0) }.toULong()
    }
    fun head(id: ULong): NativeSocketHead? = net.json { p,n -> headFn(id,p,n) }?.let {
        val value = Json.parseToJsonElement(it).jsonObject
        NativeSocketHead(value.getValue("kind").jsonPrimitive.content, value.getValue("local").address(),
            value["peer"]?.takeUnless { it is JsonNull }?.address())
    }
    fun cancel(id: ULong) { check(net.checked(cancelFn(id)) == 0L) }
    fun finished(id: ULong): Boolean = net.checked(finishedFn(id)) == 1L
    fun release(id: ULong): Boolean = net.checked(releaseFn(id)) == 0L
    fun accept(id: ULong): ULong? = net.checked(acceptFn(id)).let { if (it == -1L) null else it.also { check(it > 0) }.toULong() }
    fun read(id: ULong, bytes: ByteArray, offset: Int, length: Int): Long = bytes.usePinned {
        net.checked(readFn(id,it.addressOf(offset),length.toULong()))
    }
    fun write(id: ULong, bytes: ByteArray, offset: Int, length: Int): Long = bytes.usePinned {
        net.checked(writeFn(id,it.addressOf(offset),length.toULong()))
    }
    fun sent(id: ULong): Boolean = net.checked(sentFn(id)) == 1L
    fun shutdown(id: ULong): Boolean = net.checked(shutdownFn(id)) == 0L
    fun datagramInfo(id: ULong): NativeDatagramInfo? = net.json { p,n -> udpInfoFn(id,p,n) }?.let {
        val value = Json.parseToJsonElement(it).jsonObject
        val length = value.getValue("length").jsonPrimitive.int
        val original = value.getValue("originalLength").jsonPrimitive.int
        val truncated = value.getValue("truncated").jsonPrimitive.boolean
        check(length in 0..65507 && original in length..65536 && truncated == (length < original))
        NativeDatagramInfo(value.getValue("peer").address(),length,original,truncated)
    }
    fun readDatagram(id: ULong, length: Int): ByteArray = ByteArray(length).also { bytes ->
        val n = if (length == 0) net.checked(udpReadFn(id,null,0u))
            else bytes.usePinned { net.checked(udpReadFn(id,it.addressOf(0),length.toULong())) }
        check(n == length.toLong()) { "Datagram changed during copy" }
    }
    fun sendDatagram(id: ULong, destination: SocketAddress, bytes: ByteArray): Boolean {
        val address = destination.json().toString().encodeToByteArray()
        val result = address.usePinned { peer ->
            if (bytes.isEmpty()) net.checked(udpSendFn(id,peer.addressOf(0),address.size.toULong(),null,0u))
            else bytes.usePinned { data -> net.checked(udpSendFn(id,peer.addressOf(0),address.size.toULong(),data.addressOf(0),bytes.size.toULong())) }
        }
        check(result == 0L || result == -1L)
        return result == 0L
    }
}
internal fun SocketAddress.json(): JsonObject = buildJsonObject { put("host",host); put("port",port); put("scopeId",scopeId.toLong()) }
private fun JsonElement.address(): SocketAddress {
    val value = jsonObject
    return SocketAddress(value.getValue("host").jsonPrimitive.content,value.getValue("port").jsonPrimitive.int,
        value["scopeId"]?.jsonPrimitive?.long?.toUInt() ?: 0u)
}
