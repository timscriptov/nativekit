package com.mcal.net

import com.mcal.io.*
import kotlinx.coroutines.*
import kotlin.test.*

class NativeSocketsTest {
    private fun loopback() = SocketAddress("127.0.0.1",0)
    private suspend fun bounded(block: suspend CoroutineScope.() -> Unit) = withTimeout(20_000,block)

    @Test fun tcpUsesSharedStreamsAndHalfClose() = runBlocking { bounded {
        val runtime = SocketRuntime.open()
        try {
            assertEquals(SocketCapabilities(true,true,true),runtime.capabilities)
            runtime.listen(loopback()).use { listener ->
                val payload = ByteArray(150_017) { (it % 239).toByte() }
                val server = async {
                    listener.accept().use { peer ->
                        assertEquals(listener.localAddress,peer.localAddress)
                        val bytes = peer.readByteArray(200_000)
                        peer.write(bytes); peer.flush(); peer.shutdownOutput()
                        bytes
                    }
                }
                runtime.connect(SocketAddress("localhost",listener.localAddress.port)).use { connection ->
                    assertEquals(listener.localAddress.port,connection.remoteAddress.port)
                    ByteArraySource(payload).copyTo(connection)
                    connection.shutdownOutput(); connection.shutdownOutput()
                    assertContentEquals(payload,connection.readByteArray(200_000))
                    assertEquals(-1,connection.read(ByteArray(1)))
                    assertEquals(NetworkFailure.Closed,assertFailsWith<NetworkException> { connection.write(byteArrayOf(1)) }.kind)
                }
                assertContentEquals(payload,server.await())
            }
        } finally { runtime.closeAndJoin() }
        runtime.closeAndJoin()
    } }
    @Test fun bothDirectionsCanProgressAtTheSameTime() = runBlocking { bounded {
        val runtime = SocketRuntime.open()
        try {
            runtime.listen(loopback()).use { listener ->
                val data = ByteArray(512_017) { (it % 197).toByte() }
                val server = async {
                    listener.accept().use { peer ->
                        val sending = async { peer.write(data); peer.shutdownOutput() }
                        val bytes = peer.readByteArray(600_000)
                        sending.await(); bytes
                    }
                }
                runtime.connect(listener.localAddress).use { peer ->
                    val sending = async { peer.write(data); peer.shutdownOutput() }
                    assertContentEquals(data,peer.readByteArray(600_000)); sending.await()
                }
                assertContentEquals(data,server.await())
            }
        } finally { runtime.closeAndJoin() }
    } }
    @Test fun udpKeepsEmptyPacketsAndReportsTruncation() = runBlocking { bounded {
        val runtime = SocketRuntime.open()
        try {
            runtime.bindUdp(loopback()).use { sender ->
                runtime.bindUdp(loopback(),UdpOptions(maximumDatagramBytes=16)).use { receiver ->
                    for (data in listOf(byteArrayOf(),byteArrayOf(0,-1,17),ByteArray(300) { it.toByte() })) {
                        sender.send(data,receiver.localAddress)
                        val packet = receiver.receive()
                        assertEquals(sender.localAddress,packet.sender)
                        assertEquals(data.size,packet.originalSize); assertEquals(data.size>16,packet.truncated)
                        assertContentEquals(data.take(16).toByteArray(),packet.bytes)
                        packet.bytes.fill(99)
                        assertContentEquals(data.take(16).toByteArray(),packet.bytes)
                    }
                    assertEquals(NetworkFailure.Limit,assertFailsWith<NetworkException> { sender.send(ByteArray(65508),receiver.localAddress) }.kind)
                }
            }
        } finally { runtime.closeAndJoin() }
    } }
    @Test fun acceptTimeoutAndCapacityDoNotLoseAQueuedPeer() = runBlocking { bounded {
        val serverRuntime = SocketRuntime.open(SocketRuntimeOptions(maximumOpenSockets=2))
        val clientRuntime = SocketRuntime.open(SocketRuntimeOptions(maximumOpenSockets=1))
        try {
            serverRuntime.listen(loopback()).use { listener ->
                assertEquals(NetworkFailure.Timeout,assertFailsWith<NetworkException> { listener.accept(30) }.kind)
                val occupied = serverRuntime.bindUdp(loopback())
                clientRuntime.connect(listener.localAddress).use { client ->
                    client.write("saved".encodeToByteArray()); client.shutdownOutput()
                    assertEquals(NetworkFailure.Limit,assertFailsWith<NetworkException> { listener.accept() }.kind)
                    occupied.close()
                    listener.accept().use { peer ->
                        listener.close()
                        assertEquals("saved",peer.readByteArray(32).decodeToString())
                        peer.write("reply".encodeToByteArray()); peer.shutdownOutput()
                        assertEquals("reply",client.readByteArray(32).decodeToString())
                    }
                }
            }
        } finally { clientRuntime.closeAndJoin(); serverRuntime.closeAndJoin() }
    } }
    @Test fun cancelledReadsAndConfiguredTimeoutsCloseOnlyTheirSocket() = runBlocking { bounded {
        val runtime = SocketRuntime.open(SocketRuntimeOptions(maximumOpenSockets=4))
        try {
            runtime.listen(loopback()).use { listener ->
                val client = runtime.connect(listener.localAddress)
                val peer = listener.accept()
                assertFailsWith<TimeoutCancellationException> { withTimeout(30) { client.read(ByteArray(1)) } }
                assertEquals(NetworkFailure.Closed,assertFailsWith<NetworkException> { client.read(ByteArray(1)) }.kind)
                assertEquals(-1,peer.read(ByteArray(1)))
                client.close(); peer.close()
                runtime.bindUdp(loopback()).close()
            }
        } finally { runtime.closeAndJoin() }
        val timed = SocketRuntime.open(SocketRuntimeOptions(maximumOpenSockets=1,readTimeoutMillis=30))
        try {
            val udp = timed.bindUdp(loopback())
            assertEquals(NetworkFailure.Timeout,assertFailsWith<NetworkException> { udp.receive() }.kind)
            assertEquals(NetworkFailure.Closed,assertFailsWith<NetworkException> { udp.receive() }.kind)
            udp.close(); timed.bindUdp(loopback()).close()
        } finally { timed.closeAndJoin() }
    } }
    @Test fun runtimeCloseUnblocksEveryActiveOperation() = runBlocking { bounded {
        val runtime = SocketRuntime.open()
        val listener = runtime.listen(loopback())
        val udp = runtime.bindUdp(loopback())
        val client = runtime.connect(listener.localAddress)
        val peer = listener.accept()
        val accept = async { runCatching { listener.accept() }.exceptionOrNull() }
        val reading = async { runCatching { peer.read(ByteArray(1)) }.exceptionOrNull() }
        val datagram = async { runCatching { udp.receive() }.exceptionOrNull() }
        delay(20); runtime.closeAndJoin()
        assertNotNull(accept.await()); assertIs<NetworkException>(reading.await()); assertIs<NetworkException>(datagram.await())
        listener.close(); udp.close(); client.close(); peer.close(); runtime.closeAndJoin()
        assertEquals(NetworkFailure.Closed,assertFailsWith<NetworkException> { runtime.bindUdp(loopback()) }.kind)
    } }
    @Test fun openingCanRaceWithParentClosing() = runBlocking { bounded {
        repeat(30) { iteration ->
            val runtime = SocketRuntime.open(SocketRuntimeOptions(maximumOpenSockets=2))
            val opening = async(start=CoroutineStart.UNDISPATCHED) { runCatching { runtime.bindUdp(loopback()) } }
            val closing = launch { delay((iteration%3).toLong()); runtime.closeAndJoin() }
            try { val socket = opening.await().getOrNull(); closing.join(); socket?.close() }
            finally { runtime.closeAndJoin() }
        }
    } }
}
