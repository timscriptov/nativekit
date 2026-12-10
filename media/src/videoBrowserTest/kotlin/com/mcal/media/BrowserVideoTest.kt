@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.media

import com.mcal.io.BrowserFiles
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.w3c.files.Blob
import kotlin.js.*
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

private fun fixture(name:String):Promise<Blob> = js("fetch('/nativekit/video-tests/'+name).then(r=>{if(!r.ok)throw Error('Missing video fixture');return r.blob();})")
private fun reference(name:String):Promise<JsString> = js("fetch('/nativekit/video-tests/'+name+'.json').then(r=>{if(!r.ok)throw Error('Missing video oracle');return r.text();})")
class BrowserVideoTest {
    @Test fun h264AndFragments()=runTest(timeout=120.seconds){withContext(Dispatchers.Default){verify(listOf("bframes.mp4","fractional.mp4","signed-offsets.mp4","fragments.mp4","signed-fragments.mp4","delayed-fragments.mp4"))}}
    @Test fun mixedTracksAndWebm()=runTest(timeout=120.seconds){withContext(Dispatchers.Default){verify(listOf("av.mp4","av-fragments.mp4","av-reordered-defaults.mp4","vp8.webm","vp9.webm","bframes.mkv"))}}
    private suspend fun verify(names:List<String>) {
        val runtime=openMediaRuntime()
        try {for(name in names){
            val oracle=Json.parseToJsonElement(reference(name).await().toString()).jsonObject
            val base=oracle["streams"]!!.jsonArray[0].jsonObject["time_base"]!!.jsonPrimitive.content.split('/').map(String::toLong)
            val timestamps=oracle["packets"]!!.jsonArray.map{it.jsonObject["pts"]!!.jsonPrimitive.long*base[0]*1_000_000_000/base[1]/1000*1000}.sorted()
            val decoder=runtime.openVideo(BrowserFiles.openRead(fixture(name).await()),MediaVideoDecodeOptions(maximumWidth=160,maximumHeight=96,maximumPacketBytes=1024*1024))
            try {
                assertEquals(160,decoder.info.width);assertEquals(96,decoder.info.height);assertEquals("WebCodecs",decoder.info.backend);assertNull(decoder.info.hardwareAccelerated)
                val rgba=ByteArray(decoder.info.frameBytes);val hashes=mutableMapOf<Long,Int>();var count=0
                assertFailsWith<IllegalArgumentException>{decoder.read(ByteArray(1))}
                while(true){val frame=decoder.read(rgba);if(frame.end)break
                    assertEquals(rgba.size,frame.bytes);assertEquals(timestamps[count],frame.timestampNanos,"$name frame=$count")
                    assertTrue(rgba.indices.step(4).map{rgba[it]}.distinct().size>2,"$name empty image")
                    assertTrue((3 until rgba.size step 4).all{rgba[it].toInt() and 255==255},"$name alpha")
                    hashes[frame.timestampNanos]=rgba.contentHashCode();count++
                }
                assertEquals(30,count);assertEquals(MediaDecoderState.EndOfStream,decoder.state.value)
                for(offset in listOf(0L,400_000_000L,160_000_000L,minOf(980_000_000L,timestamps.last()-timestamps.first()-20_000_000L))){
                    val target=timestamps.first()+offset;val actual=decoder.seek(target)
                    assertEquals(timestamps.first{it>=target},actual,"$name seek=$target")
                    val frame=decoder.read(rgba);assertFalse(frame.end);assertEquals(actual,frame.timestampNanos);assertEquals(hashes[actual],rgba.contentHashCode(),"$name seek pixels")
                }
                if(name=="fractional.mp4"){
                    val actual=decoder.seek(timestamps[10]+500);assertEquals(timestamps[10],actual)
                    assertEquals(actual,decoder.read(rgba).timestampNanos)
                }
                val beyond=timestamps.last()+1_000_000_000L
                assertEquals(beyond,decoder.seek(beyond));assertTrue(decoder.read(rgba).end)
                println("MEDIA_VIDEO_BROWSER_DONE file=$name frames=$count seeks=4")
            }finally{decoder.closeAndJoin()}
            assertEquals(0,runtime.decoderCount)
        }}finally{runtime.closeAndJoin()}
    }
    @Test fun asynchronousSourceReentryCancellationAndOwnership()=runTest(timeout=90.seconds){withContext(Dispatchers.Default){
        val original=BrowserFiles.openRead(fixture("bframes.mp4").await());val bytes=ByteArray(original.size().toInt())
        try {var at=0;while(at<bytes.size){val count=original.readAt(at.toLong(),bytes,at,bytes.size-at);check(count>0);at+=count}}finally{original.closeAndJoin()}
        val options=MediaVideoDecodeOptions(maximumWidth=160,maximumHeight=96,maximumPacketBytes=1024*1024)
        val runtime=openMediaRuntime()
        try {
            val input=MediaTestInput(bytes,31);var reentered=false
            input.reading.value={input.reading.value=null;assertEquals(MediaFailure.Busy,assertFailsWith<MediaException>{runtime.closeAndJoin()}.kind);reentered=true;yield()}
            val decoder=runtime.openVideo(input,options);val rgba=ByteArray(decoder.info.frameBytes)
            assertFalse(decoder.read(rgba).end);assertTrue(reentered);assertTrue(input.reads.value>1)
            decoder.closeAndJoin();decoder.closeAndJoin();assertEquals(1,input.closed.value);assertEquals(0,runtime.decoderCount)
            val blocked=MediaTestInput(bytes,31);val entered=CompletableDeferred<Unit>()
            blocked.reading.value={entered.complete(Unit);awaitCancellation()}
            coroutineScope{val opening=async{runtime.openVideo(blocked,options)};entered.await();opening.cancelAndJoin()}
            assertEquals(1,blocked.closed.value);assertEquals(0,blocked.active.value);assertEquals(0,runtime.decoderCount)
            println("MEDIA_VIDEO_BROWSER_LIFETIME_DONE")
        }finally{runtime.closeAndJoin()}
    }}
}
