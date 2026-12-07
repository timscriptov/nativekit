@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.net

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.js.*
import kotlin.test.Test

private fun websocketFixtureUrl(): String = js("globalThis.__karma__.config.nativekitHttpUrl")
private fun recordWebSocketCompleted(base: String): Promise<JsAny?> = js("fetch(base+'/websocket-completed',{method:'POST',body:'passed'}).then(response=>{if(response.status!==201)throw new Error('Cannot record test completion');return null;})")
class WebSocketBrowserTest {
    private suspend fun scenario(block: suspend WebSocketConformance.() -> Unit) = withContext(Dispatchers.Default) {
        withTimeout(15_000) {
            WebSocketConformance(websocketFixtureUrl()) { HttpClient.open(HttpClientOptions(maximumOpenResponses = 1)) }.block()
            recordWebSocketCompleted(websocketFixtureUrl()).await()
        }
    }
    @Test fun messages() = runTest { scenario { messagesAndProtocols() } }
    @Test fun concurrentSends() = runTest { scenario { concurrentSendsAreSerialized() } }
    @Test fun peerClose() = runTest { scenario { queuedMessagesSurvivePeerCloseAndFailure() } }
    @Test fun limits() = runTest { scenario { messageLimitsDoNotCorruptFollowingFrames() } }
    @Test fun cancellation() = runTest { scenario { cancellationReleasesCapacityAndStopsHiddenReads() } }
    @Test fun parentClose() = runTest { scenario { parentCloseUnblocksReceiversAndJoins() } }
    @Test fun deadlines() = runTest { scenario { openAndCloseDeadlinesAndUpgradeFailure() } }
    @Test fun policies() = runTest { scenario { transportPoliciesAndQueueBudgetAreExplicit() } }
    @Test fun openingRace() = runTest { scenario { openingAndParentCloseCanRace() } }
}
