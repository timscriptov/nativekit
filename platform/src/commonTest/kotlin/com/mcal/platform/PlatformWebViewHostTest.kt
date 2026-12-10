@file:OptIn(com.mcal.webview.WebViewHostApi::class)
package com.mcal.platform

import com.mcal.webview.WebViewHostKind
import com.mcal.webview.WebViewOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class PlatformWebViewHostTest {
    @Test fun disposalClosesEveryRegistrationAndStopsPumpingEvenWhenOneFails() {
        val host = PlatformWebViewHost(WebViewHostKind.BrowserElement, 0, elementId = "root",
            dispatcher = Dispatchers.Unconfined, checkThread = {})
        val events = mutableListOf<String>()
        host.onPump { events += "pump" }
        host.onDispose { events += "first"; host.dispose(); error("failure") }
        host.onDispose { events += "second" }
        host.pump()
        assertFailsWith<IllegalStateException> { host.dispose() }
        host.pump(); host.dispose()
        assertEquals(listOf("pump", "first", "second"), events)
        assertFailsWith<IllegalStateException> { host.onPump {} }
    }
    @Test fun ownerCanJoinAfterNativeHostDisposal() = runTest {
        val host = PlatformWebViewHost(WebViewHostKind.BrowserElement, 0, elementId = "root",
            dispatcher = Dispatchers.Unconfined, checkThread = {})
        val owner = WebViewOwner(host)
        host.dispose()
        owner.closeAndJoin()
    }
}
