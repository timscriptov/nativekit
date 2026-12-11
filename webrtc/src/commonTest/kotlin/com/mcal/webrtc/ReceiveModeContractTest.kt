package com.mcal.webrtc

import kotlin.test.*

class ReceiveModeContractTest {
    @Test fun defaultsPreserveAutomaticAndDoNotClaimNewModes() {
        assertEquals(WebRtcReceiveMode.Automatic,WebRtcConfiguration().receiveMode)
        val old=WebRtcCapabilities("old",false,true,true,true,true,true,true)
        assertEquals(setOf(WebRtcReceiveMode.Automatic),old.receiveModes)
        assertTrue(old.decodedCodecs.isEmpty())
        requireReceiveMode(old,WebRtcReceiveMode.Automatic)
        for(mode in listOf(WebRtcReceiveMode.Decoded,WebRtcReceiveMode.Rtp))
            assertEquals(WebRtcFailure.Unavailable,assertFailsWith<WebRtcException>{requireReceiveMode(old,mode)}.kind)
    }
}
