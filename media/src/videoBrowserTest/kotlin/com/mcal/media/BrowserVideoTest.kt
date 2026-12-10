@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.media

import com.mcal.io.BrowserFiles
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.w3c.files.Blob
import kotlin.js.*
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

private fun fixture(name:String):Promise<Blob> = js("fetch('/nativekit/video-tests/'+name).then(r=>{if(!r.ok)throw Error('Missing video fixture');return r.blob();})")
private fun reference(name:String):Promise<JsString> = js("fetch('/nativekit/video-tests/'+name+'.json').then(r=>{if(!r.ok)throw Error('Missing video oracle');return r.text();})")
/** Isolated worker simulates a hardware surface without changing the production driver. */
private fun opaqueReplay(name:String,afterMicros:Double):Promise<JsString> = js("""(async()=>{
    const root=new URL('/nativekit/media/',location.href);
    const code=`const queued=[];globalThis.onmessage=event=>queued.push(event);
        const Native=globalThis.VideoDecoder;
        globalThis.VideoDecoder=class extends Native {
            static isConfigSupported(config){return config.hardwareAcceleration==='prefer-hardware'?Promise.resolve({supported:false,config}):Native.isConfigSupported(config);}
            constructor(init){const state={software:false};super({...init,output:raw=>{
                const frame=state.software||raw.timestamp<${'$'}{afterMicros}?raw:new Proxy(raw,{get:(o,k)=>k==='format'?null:typeof Reflect.get(o,k,o)==='function'?Reflect.get(o,k,o).bind(o):Reflect.get(o,k,o)});
                init.output(frame);
            }});this.testState=state;}
            configure(config){this.testState.software=config.hardwareAcceleration==='prefer-software';super.configure(config);}
        };await import('${'$'}{root}nativekit-media-worker.mjs');for(const event of queued)globalThis.onmessage(event);`;
    const url=URL.createObjectURL(new Blob([code],{type:'text/javascript'}));let api;
    try{
        const {openMediaFactory}=await import(/* webpackIgnore: true */ root+'nativekit-media.mjs');api=await openMediaFactory(null,url);
        const blob=await(await fetch('/nativekit/video-tests/'+name)).blob();
        const options=JSON.stringify({maximum_width:160,maximum_height:96,maximum_packet_bytes:65536});
        const reference=[];
        for(const preference of ['PreferSoftware','Automatic','PreferHardware']){
            const opened=await api.openVideoBlob(blob,options,preference,4);if(opened.kind)throw Error(opened.message);
            try{let count=0;
                while(true){const frame=await api.readVideo(opened.handle);if(frame.kind)throw Error(frame.message);if(frame.end)break;
                    let hash=2166136261;for(const value of frame.rgba)hash=Math.imul(hash^value,16777619);
                    const value=frame.nanos+':'+hash;
                    if(preference==='PreferSoftware')reference.push(value);else if(reference[count]!==value)throw Error('Opaque decoder replay changed frame '+count);
                    count++;
                }
                if(count!==reference.length||count===0)throw Error('Opaque decoder replay lost frames');
            }finally{const closed=await api.closeDecoder(opened.handle);if(closed.kind)throw Error(closed.message);}
        }
        return 'frames='+reference.length;
    }finally{try{if(api)await api.close();}finally{URL.revokeObjectURL(url);}}
})()""")
class BrowserVideoTest {
    @Test fun realAudioAndVideoPlayerSeeksReplaysAndJoins()=runTest(timeout=60.seconds){withContext(Dispatchers.Default){
        val runtime=openMediaRuntime()
        try {
            val source=BrowserFiles.openRead(fixture("av.mp4").await())
            val player=runtime.openVideoPlayer(source,MediaVideoPlayerOptions(video=MediaVideoDecodeOptions(maximumWidth=160,maximumHeight=96,maximumPacketBytes=65536,maximumBufferedFrames=1)))
            try {
                val preview=withTimeout(10_000){player.frame.first{it!=null}!!}
                assertEquals(160,preview.info.width);assertEquals(96,preview.info.height)
                assertEquals(1,runtime.playerCount)
                player.play();withTimeout(15_000){player.state.first{it==MediaVideoPlayerState.Ended}}
                assertTrue(player.positionNanos()>=preview.timestampNanos)
                player.seek(400_000_000L)
                val sought=withTimeout(10_000){player.frame.first{it!=null && it.generation>preview.generation}!!}
                assertTrue(sought.timestampNanos>=400_000_000L-sought.info.positionAccuracyNanos)
                assertEquals(MediaVideoPlayerState.Paused,player.state.value)
                player.play();withTimeout(15_000){player.state.first{it==MediaVideoPlayerState.Ended}}
                player.closeAndJoin()
                assertEquals(0,runtime.playerCount);assertEquals(0,runtime.decoderCount)
                println("MEDIA_REAL_AV_PLAYER_BROWSER_DONE seek=true replay=true ownedTracks=true")
            }finally{player.closeAndJoin()}
        }finally{runtime.closeAndJoin()}
    }}
    @Test fun longVp9FrameBatchesDrainAndSeek()=runTest(timeout=120.seconds){withContext(Dispatchers.Default){
        val oracle=Json.parseToJsonElement(reference("vp9-hidden.webm").await().toString()).jsonObject
        val ratio=oracle["streams"]!!.jsonArray[0].jsonObject["time_base"]!!.jsonPrimitive.content.split('/').map(String::toLong)
        val times=oracle["frames"]!!.jsonArray.map{it.jsonObject["pts"]!!.jsonPrimitive.long*ratio[0]*1_000_000_000/ratio[1]}
        assertEquals(1200,times.size)
        val runtime=openMediaRuntime()
        try {
            val decoder=runtime.openVideo(BrowserFiles.openRead(fixture("vp9-hidden.webm").await()),MediaVideoDecodeOptions(maximumWidth=160,maximumHeight=96,maximumPacketBytes=65536))
            try {
                val rgba=ByteArray(decoder.info.frameBytes);val hashes=mutableMapOf<Long,Int>();var count=0
                while(true){val frame=decoder.read(rgba);if(frame.end)break;assertEquals(times[count],frame.timestampNanos);hashes[frame.timestampNanos]=rgba.contentHashCode();count++}
                assertEquals(1200,count)
                for(index in listOf(0,300,900)){assertEquals(times[index],decoder.seek(times[index]));val frame=decoder.read(rgba);assertEquals(times[index],frame.timestampNanos);assertEquals(hashes[frame.timestampNanos],rgba.contentHashCode())}
                println("MEDIA_VIDEO_LONG_VP9_DONE frames=$count seeks=3")
            }finally{decoder.closeAndJoin()}
        }finally{runtime.closeAndJoin()}
    }}
    @Test fun opaqueHardwareFramesReplayWithoutLosingPosition()=runTest(timeout=90.seconds){withContext(Dispatchers.Default){
        assertEquals("frames=5",opaqueReplay("gray.mp4",-1_000_000_000.0).await().toString())
        assertEquals("frames=5",opaqueReplay("gray.mp4",160_000.0).await().toString())
        assertEquals("frames=30",opaqueReplay("signed-offsets.mp4",-1_000_000_000.0).await().toString())
        println("MEDIA_VIDEO_OPAQUE_REPLAY_DONE cases=3 signedTimestamps=true")
    }}
    @Test fun bt709GrayIsConvertedToSrgb()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){
        val runtime=openMediaRuntime()
        try {
            val video=runtime.openVideo(BrowserFiles.openRead(fixture("gray.mp4").await()),MediaVideoDecodeOptions(maximumWidth=32,maximumHeight=32,maximumPacketBytes=65536,hardwarePreference=MediaHardwarePreference.PreferSoftware))
            try {
                val rgba=ByteArray(video.info.frameBytes);var count=0
                while(!video.read(rgba).end){
                // Independent color oracle: BT.709 Y=126, Cb=Cr=128 -> sRGB ~140.
                for(i in rgba.indices step 4){
                    for(channel in 0..2)assertTrue((rgba[i+channel].toInt() and 255) in 138..142,"BT.709 gray must use the sRGB transfer curve")
                    assertEquals(255,rgba[i+3].toInt() and 255)
                }
                    count++
                }
                assertEquals(5,count)
                println("MEDIA_VIDEO_GRAY_BROWSER_DONE colorSpace=srgb frames=$count software=true")
            }finally{video.closeAndJoin()}
        }finally{runtime.closeAndJoin()}
    }}
    @Test fun portraitUsesDefaultLimitsAndKnownColor()=runTest(timeout=90.seconds){withContext(Dispatchers.Default){
        val runtime=openMediaRuntime()
        val baseline=runtime.bufferBytesReserved
        try {
            val video=runtime.openVideo(BrowserFiles.openRead(fixture("portrait.mp4").await()))
            try {
                assertEquals(1080,video.info.width);assertEquals(1920,video.info.height)
                val rgba=ByteArray(video.info.frameBytes);var count=0
                while(true){val frame=video.read(rgba);if(frame.end)break
                    if(count==0){var i=0;while(i<rgba.size){
                        assertTrue((rgba[i].toInt() and 255)>=250 && (rgba[i+1].toInt() and 255)<=4 && (rgba[i+2].toInt() and 255)<=4 && (rgba[i+3].toInt() and 255)==255,"Expected opaque red RGBA")
                        i+=4
                    }};count++
                }
                assertEquals(5,count);println("MEDIA_VIDEO_PORTRAIT_BROWSER_DONE width=1080 height=1920 frames=$count color=red")
            }finally{video.closeAndJoin()}
            assertEquals(baseline,runtime.bufferBytesReserved)
        }finally{runtime.closeAndJoin()}
    }}
    @Test fun h264AndFragments()=runTest(timeout=120.seconds){withContext(Dispatchers.Default){verify(listOf("bframes.mp4","fractional.mp4","signed-offsets.mp4","fragments.mp4","signed-fragments.mp4","delayed-fragments.mp4"))}}
    @Test fun mixedTracksAndWebm()=runTest(timeout=120.seconds){withContext(Dispatchers.Default){verify(listOf("av.mp4","av-fragments.mp4","av-reordered-defaults.mp4","vp8.webm","vp9.webm","bframes.mkv"))}}
    @Test fun softwareDelayedFramesAndSeek()=runTest(timeout=120.seconds){withContext(Dispatchers.Default){verify(listOf("bframes.mp4","fragments.mp4","vp9.webm"),MediaHardwarePreference.PreferSoftware)}}
    private suspend fun verify(names:List<String>,preference:MediaHardwarePreference=MediaHardwarePreference.Automatic) {
        val runtime=openMediaRuntime()
        try {for(name in names){
            val oracle=Json.parseToJsonElement(reference(name).await().toString()).jsonObject
            val base=oracle["streams"]!!.jsonArray[0].jsonObject["time_base"]!!.jsonPrimitive.content.split('/').map(String::toLong)
            val timestamps=oracle["packets"]!!.jsonArray.map{it.jsonObject["pts"]!!.jsonPrimitive.long*base[0]*1_000_000_000/base[1]/1000*1000}.sorted()
            val decoder=runtime.openVideo(BrowserFiles.openRead(fixture(name).await()),MediaVideoDecodeOptions(maximumWidth=160,maximumHeight=96,maximumPacketBytes=1024*1024,hardwarePreference=preference))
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
