@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.net

import kotlin.js.*
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest

private fun rawSocketsCompleted(): Promise<JsAny?> = js("fetch(globalThis.__karma__.config.nativekitHttpUrl+'/raw-socket-completed',{method:'POST',body:'passed'}).then(response=>{if(response.status!==201)throw new Error('Cannot record test completion');return null;})")
class BrowserSocketsTest {
    @Test fun unavailableBrowserTransportsAreExplicitAndNeedNoAdapter() = runTest {
        withContext(Dispatchers.Default) { withTimeout(10_000) {
            val runtime = SocketRuntime.open()
            assertEquals(SocketCapabilities(false,false,false),runtime.capabilities)
            val local = SocketAddress("127.0.0.1",0)
            assertEquals(NetworkFailure.Unsupported,assertFailsWith<NetworkException> { runtime.connect(SocketAddress("example.com",443)) }.kind)
            assertEquals(NetworkFailure.Unsupported,assertFailsWith<NetworkException> { runtime.listen(local) }.kind)
            assertEquals(NetworkFailure.Unsupported,assertFailsWith<NetworkException> { runtime.bindUdp(local) }.kind)
            runtime.closeAndJoin(); runtime.closeAndJoin()
            assertEquals(NetworkFailure.Closed,assertFailsWith<NetworkException> { runtime.bindUdp(local) }.kind)
            rawSocketsCompleted().await()
        } }
    }
}
