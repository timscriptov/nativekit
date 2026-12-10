@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.media

import com.mcal.io.NativeFiles
import kotlinx.cinterop.toKString
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import platform.posix.getenv
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

/** Actual public Kotlin API + native IO callback + optional system decoder. */
class NativeVideoTest {
    @Test fun bt709GrayIsConvertedToSrgb()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){
        val runtime=openMediaRuntime()
        try {
            val video=runtime.openVideo(NativeFiles.openRead("$directory/gray.mp4"),MediaVideoDecodeOptions(maximumWidth=32,maximumHeight=32,maximumPacketBytes=65536))
            try {
                val rgba=ByteArray(video.info.frameBytes);assertFalse(video.read(rgba).end)
                // Limited-range Y=126, Cb=Cr=128 in BT.709 is approximately sRGB 140.
                for(i in rgba.indices step 4){
                    for(channel in 0..2)assertTrue((rgba[i+channel].toInt() and 255) in 138..142,"BT.709 gray must use the sRGB transfer curve")
                    assertEquals(255,rgba[i+3].toInt() and 255)
                }
                println("MEDIA_VIDEO_GRAY_NATIVE_DONE colorSpace=srgb")
            }finally{video.closeAndJoin()}
        }finally{runtime.closeAndJoin()}
    }}
    @Test fun portraitUsesDefaultLimitsAndKnownColor()=runTest(timeout=90.seconds){withContext(Dispatchers.Default){
        val runtime=openMediaRuntime()
        try {
            val video=runtime.openVideo(NativeFiles.openRead("$directory/portrait.mp4"))
            try {
                assertEquals(1080,video.info.width);assertEquals(1920,video.info.height)
                val rgba=ByteArray(video.info.frameBytes);var count=0
                while(true){val frame=video.read(rgba);if(frame.end)break
                    if(count==0){var i=0;while(i<rgba.size){
                        assertTrue((rgba[i].toInt() and 255)>=250 && (rgba[i+1].toInt() and 255)<=4 && (rgba[i+2].toInt() and 255)<=4 && (rgba[i+3].toInt() and 255)==255,"Expected opaque red RGBA")
                        i+=4
                    }};count++
                }
                assertEquals(5,count);println("MEDIA_VIDEO_PORTRAIT_NATIVE_DONE width=1080 height=1920 frames=$count color=red")
            }finally{video.closeAndJoin()}
            assertEquals(0,runtime.bufferBytesReserved)
        }finally{runtime.closeAndJoin()}
    }}
    private val directory get()=checkNotNull(getenv("NATIVEKIT_VIDEO_FIXTURES")?.toKString())
    private suspend fun bytes(name:String):ByteArray {
        val source=NativeFiles.openRead("$directory/$name")
        try {
            val size=source.size();check(size in 1..4_000_000)
            val result=ByteArray(size.toInt());var at=0
            while(at<result.size){val n=source.readAt(at.toLong(),result,at,minOf(65536,result.size-at));check(n>0);at+=n}
            return result
        }finally{source.closeAndJoin()}
    }
    @Test fun framesAndSeekThroughCommonApi()=runTest(timeout=90.seconds){withContext(Dispatchers.Default){
        val runtime=openMediaRuntime()
        try {for(name in listOf("bframes.mp4","fractional.mp4","signed-offsets.mp4","fragments.mp4","signed-fragments.mp4","delayed-fragments.mp4","av.mp4","av-fragments.mp4","av-reordered-defaults.mp4","vp8.webm","vp9.webm","bframes.mkv")){
            val oracle=Json.parseToJsonElement(bytes("$name.json").decodeToString()).jsonObject
            val base=oracle["streams"]!!.jsonArray[0].jsonObject["time_base"]!!.jsonPrimitive.content.split('/').map(String::toLong)
            val times=oracle["packets"]!!.jsonArray.map{it.jsonObject["pts"]!!.jsonPrimitive.long*base[0]*1_000_000_000/base[1]}.sorted()
            val options=MediaVideoDecodeOptions(maximumWidth=160,maximumHeight=96,maximumPacketBytes=65536)
            val decoder=runtime.openVideo(NativeFiles.openRead("$directory/$name"),options)
            try {
                assertEquals("GStreamer",decoder.info.backend);assertEquals(160,decoder.info.width);assertEquals(96,decoder.info.height)
                val rgba=ByteArray(decoder.info.frameBytes+16){42};val hashes=mutableMapOf<Long,Int>();var count=0
                assertFailsWith<IllegalArgumentException>{decoder.read(ByteArray(1))}
                while(true){val frame=decoder.read(rgba,8);if(frame.end)break
                    assertEquals(times[count],frame.timestampNanos,"$name frame $count");assertEquals(decoder.info.frameBytes,frame.bytes)
                    assertTrue((0 until 8).all{rgba[it]==42.toByte()} && (rgba.size-8 until rgba.size).all{rgba[it]==42.toByte()})
                    assertTrue((11 until rgba.size-8 step 4).all{rgba[it].toInt() and 255==255})
                    hashes[frame.timestampNanos]=rgba.contentHashCode();count++
                }
                assertEquals(30,count);assertEquals(MediaDecoderState.EndOfStream,decoder.state.value)
                for(offset in listOf(0L,400_000_000L,160_000_000L,minOf(980_000_000L,times.last()-times.first()-20_000_000L))){
                    val target=times.first()+offset;val actual=decoder.seek(target);assertEquals(times.first{it>=target},actual)
                    val frame=decoder.read(rgba,8);assertFalse(frame.end);assertEquals(actual,frame.timestampNanos);assertEquals(hashes[actual],rgba.contentHashCode())
                }
                val end=times.last()+1_000_000_000;assertEquals(end,decoder.seek(end));assertTrue(decoder.read(rgba,8).end)
                println("MEDIA_VIDEO_KOTLIN_NATIVE_DONE file=$name frames=$count seeks=4")
            }finally{decoder.closeAndJoin()}
            assertEquals(0,runtime.decoderCount);assertEquals(0,runtime.bufferBytesReserved)
        }}finally{runtime.closeAndJoin()}
    }}
    @Test fun asynchronousSourceReentryAndCancelledOpenJoin()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){
        val encoded=bytes("bframes.mp4");val runtime=openMediaRuntime();val options=MediaVideoDecodeOptions(maximumWidth=160,maximumHeight=96,maximumPacketBytes=65536)
        try {
            val input=MediaTestInput(encoded,31);var entered=false
            input.reading.value={input.reading.value=null;assertEquals(MediaFailure.Busy,assertFailsWith<MediaException>{runtime.closeAndJoin()}.kind);entered=true;yield()}
            val decoder=runtime.openVideo(input,options);assertFalse(decoder.read(ByteArray(decoder.info.frameBytes)).end);assertTrue(entered)
            decoder.closeAndJoin();decoder.closeAndJoin();assertEquals(1,input.closed.value);assertEquals(0,input.active.value)
            val blocked=MediaTestInput(encoded,31);val ready=CompletableDeferred<Unit>()
            blocked.reading.value={ready.complete(Unit);awaitCancellation()}
            coroutineScope{val opening=async{runtime.openVideo(blocked,options)};ready.await();opening.cancelAndJoin()}
            assertEquals(1,blocked.closed.value);assertEquals(0,blocked.active.value);assertEquals(0,runtime.decoderCount)
        }finally{runtime.closeAndJoin()}
    }}
}
