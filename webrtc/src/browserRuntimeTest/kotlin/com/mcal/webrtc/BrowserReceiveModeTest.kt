package com.mcal.webrtc

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class BrowserReceiveModeTest {
    @Test fun rtpModeFailsBeforePeerCreationAndDefaultRemainsUsable() = runTest { withContext(Dispatchers.Default) {
        verifyWebRtcGateEnvironment()
        val owner=CoroutineScope(Dispatchers.Default+Job())
        val runtime=WebRtcRuntime.open(owner,WebRtcRuntimeOptions(maximumPeers=1))
        try {
            assertTrue(WebRtcReceiveMode.Automatic in runtime.capabilities.receiveModes)
            assertFalse(WebRtcReceiveMode.Rtp in runtime.capabilities.receiveModes)
            assertEquals(WebRtcFailure.Unavailable,assertFailsWith<WebRtcException>{runtime.createPeer(WebRtcConfiguration(receiveMode=WebRtcReceiveMode.Rtp))}.kind)
            val peer=runtime.createPeer()
            try { assertEquals(WebRtcFailure.Unavailable,assertFailsWith<WebRtcException>{peer.readRtp("1")}.kind) }
            finally {peer.closeAndJoin()}
        } finally {withContext(NonCancellable){runtime.closeAndJoin();owner.cancel();owner.coroutineContext[Job]!!.join()}}
    } }
}
