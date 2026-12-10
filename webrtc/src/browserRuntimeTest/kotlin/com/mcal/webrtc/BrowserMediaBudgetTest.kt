package com.mcal.webrtc

import com.mcal.capture.VideoFrame
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class BrowserMediaBudgetTest {
    @Test fun budgetIsSharedAndReleasedByTrackAndPeerClose() = runTest { withContext(Dispatchers.Default) {
        verifyWebRtcGateEnvironment()
        val owner=CoroutineScope(Dispatchers.Default+Job())
        val runtime=WebRtcRuntime.open(owner,WebRtcRuntimeOptions(maximumPeers=2,maximumTracksPerPeer=4,maximumBufferBytes=1024*1024))
        try {
            val first=runtime.createPeer();val second=runtime.createPeer()
            try {
                val full=first.addVideoTrack(WebRtcVideoOptions(512,512,25))
                assertEquals(WebRtcFailure.Limit,assertFailsWith<WebRtcException>{second.addVideoTrack(WebRtcVideoOptions(16,16,25))}.kind)
                val audio=second.addAudioTrack();assertTrue(second.activate())
                assertFalse(second.writeAudio(audio.id,FloatArray(960){0.25f},1))
                val frame=VideoFrame(512,512,ByteArray(512*512*4){17},0)
                assertEquals(WebRtcFailure.Limit,assertFailsWith<WebRtcException>{first.writeVideo(full.id,frame)}.kind)
                assertTrue(frame.rgba.all{it==17.toByte()})
                first.removeTrack(full.id)
                assertTrue(second.writeAudio(audio.id,FloatArray(960){0.25f},1))
                val small=second.addVideoTrack(WebRtcVideoOptions(16,16,25))
                val smallFrame=VideoFrame(16,16,ByteArray(16*16*4){42},0)
                second.writeVideo(small.id,smallFrame);assertTrue(smallFrame.rgba.all{it==42.toByte()})
                assertEquals(WebRtcFailure.Limit,assertFailsWith<WebRtcException>{first.addVideoTrack(WebRtcVideoOptions(512,512,25))}.kind)
                second.closeAndJoin()
                val replacement=first.addVideoTrack(WebRtcVideoOptions(512,512,25))
                first.removeTrack(replacement.id)
            } finally {first.closeAndJoin();second.closeAndJoin()}
        } finally {withContext(NonCancellable){runtime.closeAndJoin();owner.cancel();owner.coroutineContext[Job]!!.join()}}
    } }
}
