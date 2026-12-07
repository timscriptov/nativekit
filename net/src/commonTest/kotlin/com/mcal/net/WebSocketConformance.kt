package com.mcal.net

import com.mcal.io.use
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlin.test.*

internal class WebSocketConformance(private val base: String, private val open: suspend () -> HttpClient) {
    private fun request(mode: String, headers: HttpHeaders = HttpHeaders(), protocols: List<String> = emptyList()) =
        WebSocketRequest(base.replaceFirst("http", "ws") + "/ws/" + mode, headers, protocols)
    suspend fun messagesAndProtocols() {
        val client = open()
        try {
            val custom = client.webSocketCapabilities.customHeaders
            val headers = if (custom) HttpHeaders(listOf("X-Custom" to "present")) else HttpHeaders()
            client.webSocket(request("echo", headers, listOf("chat"))).use { socket ->
                assertEquals("chat", socket.protocol)
                assertEquals(WebSocketState.Open, socket.state.value)
                if (custom) assertEquals("present", socket.responseHeaders?.get("x-fixture-header"))
                else assertNull(socket.responseHeaders)
                for (message in listOf(WebSocketMessage.Text("Привет 🌸"), WebSocketMessage.Binary(byteArrayOf(0, -1, 17)),
                    WebSocketMessage.Text(""), WebSocketMessage.Binary(byteArrayOf()))) {
                    socket.send(message)
                    val received = socket.receive()
                    when (message) {
                        is WebSocketMessage.Text -> assertEquals(message, received)
                        is WebSocketMessage.Binary -> assertContentEquals(message.bytes, assertIs<WebSocketMessage.Binary>(received).bytes)
                    }
                }
                val source = byteArrayOf(1, 2, 3)
                val snapshot = WebSocketMessage.Binary(source)
                source.fill(9); snapshot.bytes.fill(8)
                socket.send(snapshot)
                assertContentEquals(byteArrayOf(1, 2, 3), assertIs<WebSocketMessage.Binary>(socket.receive()).bytes)
            }
        } finally { client.closeAndJoin() }
    }
    suspend fun concurrentSendsAreSerialized() = coroutineScope {
        val client = open()
        try {
            client.webSocket(request("echo"), WebSocketOptions(maximumQueuedMessages = 32)).use { socket ->
                val reads = async { List(20) { assertIs<WebSocketMessage.Text>(socket.receive()).text }.toSet() }
                (0 until 20).map { async { socket.send(WebSocketMessage.Text(it.toString())) } }.awaitAll()
                assertEquals((0 until 20).map { it.toString() }.toSet(), reads.await())
            }
        } finally { client.closeAndJoin() }
    }
    suspend fun queuedMessagesSurvivePeerCloseAndFailure() {
        val client = open()
        try {
            client.webSocket(request("peer-close")).use { socket ->
                delay(30)
                assertEquals(WebSocketMessage.Text("prefix 🌸"), socket.receive())
                assertContentEquals(byteArrayOf(), assertIs<WebSocketMessage.Binary>(socket.receive()).bytes)
                assertNull(socket.receive())
                socket.state.first { it == WebSocketState.Closed }
                assertEquals(WebSocketCloseInfo(1000, "bye", true), socket.closeInfo)
            }
            client.webSocket(request("fail")).use { socket ->
                delay(30)
                assertEquals(WebSocketMessage.Text("prefix 🌸"), socket.receive())
                assertEquals(NetworkFailure.Transport, assertFailsWith<NetworkException> { socket.receive() }.kind)
            }
        } finally { client.closeAndJoin() }
    }
    suspend fun messageLimitsDoNotCorruptFollowingFrames() {
        val client = open()
        try {
            client.webSocket(request("echo"), WebSocketOptions(maximumMessageBytes = 16)).use { socket ->
                assertEquals(NetworkFailure.Limit, assertFailsWith<NetworkException> { socket.send(WebSocketMessage.Binary(ByteArray(17))) }.kind)
                socket.send(WebSocketMessage.Text("still open"))
                assertEquals(WebSocketMessage.Text("still open"), socket.receive())
            }
            client.webSocket(request("big"), WebSocketOptions(maximumMessageBytes = 128)).use { socket ->
                assertEquals(NetworkFailure.Limit, assertFailsWith<NetworkException> { socket.receive() }.kind)
            }
        } finally { client.closeAndJoin() }
    }
    suspend fun cancellationReleasesCapacityAndStopsHiddenReads() {
        val client = open()
        try {
            assertFailsWith<TimeoutCancellationException> { withTimeout(40) { client.webSocket(request("slow-open")) } }
            val socket = client.webSocket(request("echo"))
            assertFailsWith<TimeoutCancellationException> { withTimeout(40) { socket.receive() } }
            assertEquals(NetworkFailure.Closed, assertFailsWith<NetworkException> { socket.receive() }.kind)
            socket.close(); socket.close()
            client.webSocket(request("echo")).use { it.send(WebSocketMessage.Text("next")); assertEquals(WebSocketMessage.Text("next"), it.receive()) }
        } finally { client.closeAndJoin() }
    }
    suspend fun parentCloseUnblocksReceiversAndJoins() = coroutineScope {
        val client = open()
        val socket = client.webSocket(request("echo"))
        val receive = async { runCatching { socket.receive() }.exceptionOrNull() }
        delay(30)
        client.closeAndJoin()
        assertIs<NetworkException>(receive.await())
        socket.close(); client.closeAndJoin()
        assertEquals(WebSocketState.Closed, socket.state.value)
        assertEquals(NetworkFailure.Closed, assertFailsWith<NetworkException> { client.webSocket(request("echo")) }.kind)
    }
    suspend fun openAndCloseDeadlinesAndUpgradeFailure() {
        val client = open()
        try {
            assertEquals(NetworkFailure.Timeout, assertFailsWith<NetworkException> {
                client.webSocket(request("slow-open"), WebSocketOptions(openTimeoutMillis = 40))
            }.kind)
            val rejected = assertFailsWith<NetworkException> { client.webSocket(request("denied")) }
            if (client.webSocketCapabilities.upgradeStatus) assertEquals(403, rejected.httpStatus) else assertNull(rejected.httpStatus)
            val socket = client.webSocket(request("no-close"), WebSocketOptions(closeTimeoutMillis = 40))
            socket.close(3001, "done")
            assertEquals(WebSocketState.Failed, socket.state.value)
            assertFalse(checkNotNull(socket.closeInfo).wasClean)
            socket.close()
        } finally { client.closeAndJoin() }
    }
    suspend fun transportPoliciesAndQueueBudgetAreExplicit() {
        val client = open()
        try {
            if (!client.webSocketCapabilities.customHeaders) {
                assertEquals(NetworkFailure.Unsupported, assertFailsWith<NetworkException> {
                    client.webSocket(request("echo", HttpHeaders(listOf("X-Custom" to "one"))))
                }.kind)
            }
            if (!client.webSocketCapabilities.receiveBackpressure) {
                client.webSocket(request("flood"), WebSocketOptions(maximumQueuedMessages = 1)).use { socket ->
                    delay(100)
                    assertEquals(WebSocketMessage.Text("queued"), socket.receive())
                    assertEquals(NetworkFailure.Limit, assertFailsWith<NetworkException> { socket.receive() }.kind)
                }
            }
            client.webSocket(request("echo")).use { socket ->
                assertFailsWith<IllegalArgumentException> { socket.close(1006) }
                assertFailsWith<IllegalArgumentException> { socket.close(1000, "🌸".repeat(31)) }
                assertEquals(WebSocketState.Open, socket.state.value)
            }
        } finally { client.closeAndJoin() }
    }
    suspend fun openingAndParentCloseCanRace() {
        repeat(30) { iteration ->
            coroutineScope {
                val client = open()
                val opening = async(start = CoroutineStart.UNDISPATCHED) { runCatching { client.webSocket(request("echo")) } }
                val closing = launch { delay((iteration % 3).toLong()); client.closeAndJoin() }
                try {
                    val socket = opening.await().getOrNull()
                    closing.join()
                    socket?.close()
                } finally { client.closeAndJoin() }
            }
        }
    }
}
