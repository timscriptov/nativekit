package com.mcal.media

import com.mcal.io.RandomAccessSource
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

private class VideoTestDriver(val entered:CompletableDeferred<Unit>?=null):MediaVideoDecoderDriver {
    override val info=MediaVideoInfo(1u,2,2,"test","test",null,0,1,"test")
    var stops=0;var closes=0
    override fun stop(){stops++}
    override suspend fun read(destination:ByteArray,offsetBytes:Int):MediaVideoRead {
        entered?.let{it.complete(Unit);awaitCancellation()}
        repeat(16){destination[offsetBytes+it]=7};return MediaVideoRead(16,0,1,false)
    }
    override suspend fun seek(timestampNanos:Long)=timestampNanos
    override suspend fun closeAndJoin(){closes++}
}
private class VideoTestFactory(val create:suspend()->MediaVideoDecoderDriver):MediaFactory {
    override val bufferBytes=0
    override suspend fun openAudio(source:RandomAccessSource,options:MediaDecodeOptions):MediaDecoderDriver=error("unused")
    override suspend fun openVideo(source:RandomAccessSource,options:MediaVideoDecodeOptions)=create()
    override suspend fun closeAndJoin(){}
}
class MediaVideoLifecycleTest {
    private val options=MediaVideoDecodeOptions(maximumWidth=2,maximumHeight=2,maximumPacketBytes=16,maximumBufferedFrames=1)
    @Test fun ownsSourceAndBudgetAndValidatesCallerStorage()=runTest{withContext(Dispatchers.Default){
        val driver=VideoTestDriver();val root=MediaRuntime(VideoTestFactory{driver},MediaRuntimeOptions(maximumBufferBytes=1024*1024))
        val source=MediaTestInput(byteArrayOf(1))
        try {
            val decoder=root.openVideo(source,options);assertEquals(1,root.decoderCount)
            assertFailsWith<IllegalArgumentException>{decoder.read(ByteArray(1))}
            val output=ByteArray(20){3};assertEquals(16,decoder.read(output,2).bytes)
            assertEquals(3,output.first().toInt());assertEquals(3,output.last().toInt());assertEquals(7,output[2].toInt())
            decoder.closeAndJoin();decoder.closeAndJoin()
            assertEquals(1,source.closed.value);assertEquals(1,driver.stops);assertEquals(1,driver.closes)
            assertEquals(0,root.decoderCount);assertEquals(0,root.bufferBytesReserved)
        }finally{root.closeAndJoin()}
    }}
    @Test fun cancellingOpenAndReadJoinsResources()=runTest{withContext(Dispatchers.Default){
        val openEntered=CompletableDeferred<Unit>();val first=MediaTestInput(byteArrayOf(1))
        val root=MediaRuntime(VideoTestFactory{openEntered.complete(Unit);awaitCancellation()},MediaRuntimeOptions())
        try{coroutineScope{val opening=async{root.openVideo(first,options)};openEntered.await();opening.cancelAndJoin()}
            assertEquals(1,first.closed.value);assertEquals(0,root.decoderCount)
        }finally{root.closeAndJoin()}
        val readEntered=CompletableDeferred<Unit>();val driver=VideoTestDriver(readEntered);val second=MediaTestInput(byteArrayOf(1))
        val other=MediaRuntime(VideoTestFactory{driver},MediaRuntimeOptions())
        try{val decoder=other.openVideo(second,options)
            coroutineScope{val reading=async{decoder.read(ByteArray(16))};readEntered.await();reading.cancelAndJoin()}
            assertEquals(1,second.closed.value);assertEquals(1,driver.closes);assertEquals(0,other.decoderCount)
        }finally{other.closeAndJoin()}
    }}
    @Test fun overBudgetFailsBeforeOpeningAndStillClosesTransferredSource()=runTest{withContext(Dispatchers.Default){
        val source=MediaTestInput(byteArrayOf(1));var opened=false
        val root=MediaRuntime(VideoTestFactory{opened=true;VideoTestDriver()},MediaRuntimeOptions(maximumBufferBytes=65536))
        try{assertEquals(MediaFailure.Limit,assertFailsWith<MediaException>{root.openVideo(source,options)}.kind)
            assertFalse(opened);assertEquals(1,source.closed.value);assertEquals(0,root.decoderCount)
        }finally{root.closeAndJoin()}
    }}
}
