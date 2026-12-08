package com.mcal.media

import com.mcal.audio.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class BrowserMediaPlayerAutoplayTest {
    @Test fun suspendedOutputAndActivationDoNotBlockPositionPauseOrClose()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){
        val media = openMediaRuntime(); val input = MediaTestInput(mediaTestWave(48000))
        try {
            val player = media.openAudioPlayer(input,MediaAudioPlayerOptions(
                output=AudioMixerOptions(output=AudioStreamOptions(sampleRate=48000,channels=2,queueFrames=128),blockFrames=64),
                source=AudioMixerChannelOptions(queueFrames=128,paused=false),decodeBufferFrames=64))
            withTimeout(2000){player.outputState.first{it==AudioStreamState.Suspended}}
            delay(50); val before = withTimeout(2000){player.position()}
            assertEquals(0L,before.sourceFrame); assertTrue(before.decodedFrames>0); assertTrue(before.pendingFrames>0); assertFalse(before.complete)
            coroutineScope {
                val activation = async { runCatching { player.play() } }
                delay(50); assertFalse(activation.isCompleted)
                withTimeout(2000){player.pause()}; assertEquals(MediaPlayerState.Paused,player.state.value)
                assertEquals(0L,withTimeout(2000){player.position()}.sourceFrame)
                withTimeout(2000){media.closeAndJoin()}; assertTrue(activation.await().isFailure)
            }
            assertEquals(1,input.closed.value); assertEquals(0,media.playerCount); assertEquals(0,media.decoderCount)
            assertEquals(MediaPlayerState.Closed,player.state.value)
        } finally { media.closeAndJoin() }
        println("MEDIA_PLAYER_AUTOPLAY_CLOSE_DONE")
    }}
}
