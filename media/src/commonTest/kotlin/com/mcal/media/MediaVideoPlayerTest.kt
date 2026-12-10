package com.mcal.media

import com.mcal.io.RandomAccessSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class MediaVideoPlayerTest {
    @Test fun clockFollowsConsumedAudioThenContinuesSilently(){
        var now=0L;val clock=MediaVideoClock{now}
        clock.reset(10,true,true);now=100;assertEquals(10,clock.position())
        clock.audio(50,false);now=200;assertEquals(50,clock.position())
        clock.audio(80,true);now=250;assertEquals(130,clock.position())
        clock.pause();now=500;assertEquals(130,clock.position())
        clock.play();now=520;assertEquals(150,clock.position())
        clock.reset(1000,false,false);now=900;assertEquals(1000,clock.position())
        clock.play();now=950;assertEquals(1050,clock.position())
    }
    private class Factory: MediaFactory {
        override val bufferBytes=0
        var active=0
        override suspend fun openAudio(source: RandomAccessSource,options: MediaDecodeOptions): MediaDecoderDriver=throw MediaException(MediaFailure.Unsupported,"No audio track")
        override suspend fun openVideo(source: RandomAccessSource,options: MediaVideoDecodeOptions): MediaVideoDecoderDriver {
            active++
            return object: MediaVideoDecoderDriver {
                override val info=MediaVideoInfo(1u,2,2,"test","test",30_000_000,0,1,"test")
                var index=0
                override fun stop()=Unit
                override suspend fun seek(timestampNanos: Long): Long {index=(timestampNanos/10_000_000).coerceIn(0,3).toInt();return index*10_000_000L}
                override suspend fun read(destination: ByteArray,offsetBytes: Int): MediaVideoRead {
                    currentCoroutineContext().ensureActive()
                    if(index==3)return MediaVideoRead(0,0,0,true)
                    destination.fill(index.toByte(),offsetBytes,offsetBytes+16)
                    return MediaVideoRead(16,index++*10_000_000L,10_000_000,false)
                }
                override suspend fun closeAndJoin(){active--}
            }
        }
        override suspend fun closeAndJoin(){assertEquals(0,active)}
    }
    private val options=MediaVideoPlayerOptions(video=MediaVideoDecodeOptions(maximumWidth=2,maximumHeight=2,maximumPacketBytes=16,maximumBufferedFrames=1),audioMode=MediaVideoAudio.Disabled)
    @Test fun previewSeekReplayAndRootCloseOwnAllResources()=runTest{withContext(Dispatchers.Default){
        val factory=Factory();val root=MediaRuntime(factory,MediaRuntimeOptions(maximumPlayers=1));val input=MediaTestInput(byteArrayOf(1))
        try {
            val player=root.openVideoPlayer(input,options)
            val first=withTimeout(3000){player.frame.first{it!=null}!!};assertEquals(0L,first.timestampNanos)
            assertEquals(1,root.playerCount);assertEquals(MediaVideoPlayerState.Paused,player.state.value)
            val copy=first.copyPixels();copy.fill(99);assertEquals(0,first.copyPixels()[0].toInt())
            player.seek(20_000_000)
            val next=withTimeout(3000){player.frame.first{it!=null && it.generation>first.generation}!!}
            assertEquals(20_000_000L,next.timestampNanos);assertEquals(2,next.copyPixels()[0].toInt())
            assertEquals(MediaVideoPlayerState.Paused,player.state.value)
            player.play();withTimeout(3000){player.state.first{it==MediaVideoPlayerState.Ended}}
            assertEquals(0,factory.active)
            player.play();withTimeout(3000){player.state.first{it==MediaVideoPlayerState.Ended}}
            root.closeAndJoin();assertEquals(1,input.closed.value);assertEquals(0,root.playerCount);assertEquals(0,root.decoderCount);assertEquals(0,root.bufferBytesReserved)
            assertNull(player.frame.value)
        }finally{root.closeAndJoin()}
    }}
    @Test fun requiredAudioFailureClosesTransferredInput()=runTest{withContext(Dispatchers.Default){
        val root=MediaRuntime(Factory(),MediaRuntimeOptions());val input=MediaTestInput(byteArrayOf(1))
        try {
            // Avoid an OS device dependency: fail the internal audio factory explicitly.
            assertFailsWith<MediaException>{openMediaVideoPlayer(root,input,options.copy(audioMode=MediaVideoAudio.Required),true){throw MediaException(MediaFailure.Unsupported,"No output")}}
            assertEquals(1,input.closed.value);assertEquals(0,root.playerCount);assertEquals(0,root.bufferBytesReserved)
        }finally{root.closeAndJoin()}
    }}
}
