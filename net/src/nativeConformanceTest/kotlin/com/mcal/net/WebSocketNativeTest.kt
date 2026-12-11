@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.net

import kotlinx.cinterop.*
import kotlinx.coroutines.*
import platform.posix.getenv
import kotlin.test.Test
import kotlin.test.assertEquals

class WebSocketNativeTest {
    private suspend fun scenario(block: suspend WebSocketConformance.() -> Unit) = withTimeout(15_000) {
        WebSocketConformance(checkNotNull(getenv("NATIVEKIT_NET_TEST_URL")?.toKString())) {
            HttpClient.open(HttpClientOptions(systemProxy = false, maximumOpenResponses = 1))
        }.block()
    }
    @Test fun messages() = runBlocking { scenario { messagesAndProtocols() } }
    @Test fun concurrentSends() = runBlocking { scenario { concurrentSendsAreSerialized() } }
    @Test fun peerClose() = runBlocking { scenario { queuedMessagesSurvivePeerCloseAndFailure() } }
    @Test fun limits() = runBlocking { scenario { messageLimitsDoNotCorruptFollowingFrames() } }
    @Test fun cancellation() = runBlocking { scenario { cancellationReleasesCapacityAndStopsHiddenReads() } }
    @Test fun parentClose() = runBlocking { scenario { parentCloseUnblocksReceiversAndJoins() } }
    @Test fun deadlines() = runBlocking { scenario { openAndCloseDeadlinesAndUpgradeFailure() } }
    @Test fun policies() = runBlocking { scenario { transportPoliciesAndQueueBudgetAreExplicit() } }
    @Test fun openingRace() = runBlocking { scenario { openingAndParentCloseCanRace() } }
    @Test fun utf8HandshakeHeaderUsesExactWireBytes() = runBlocking {
        val base = checkNotNull(getenv("NATIVEKIT_NET_TEST_URL")?.toKString()).replaceFirst("http", "ws")
        val client = HttpClient.open(HttpClientOptions(systemProxy = false))
        try {
            val socket = client.webSocket(WebSocketRequest(base + "/ws/echo", headers = HttpHeaders().plusUtf8("X-Custom", "café-你")))
            try { assertEquals("café-你", socket.responseHeaders?.getUtf8("X-Fixture-Header")) }
            finally { socket.close() }
        } finally { client.closeAndJoin() }
    }
}
