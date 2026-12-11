@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.webrtc

import com.mcal.capture.VideoFrame
import kotlinx.atomicfu.atomic
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

private class RtcApi(val library: WebRtcLibrary) {
    val open=library.symbol("nk_webrtc_open").reinterpret<CFunction<(CPointer<ByteVar>,ULong)->ULong>>()
    val request=library.symbol("nk_webrtc_request").reinterpret<CFunction<(ULong,CPointer<ByteVar>,ULong)->ULong>>()
    val poll=library.symbol("nk_webrtc_job_poll").reinterpret<CFunction<(ULong,CPointer<ByteVar>?,ULong)->Long>>()
    val cancel=library.symbol("nk_webrtc_job_cancel").reinterpret<CFunction<(ULong)->Unit>>()
    val release=library.symbol("nk_webrtc_job_release").reinterpret<CFunction<(ULong)->Int>>()
    val event=library.symbol("nk_webrtc_event").reinterpret<CFunction<(ULong,ULong,CPointer<ByteVar>?,ULong)->Long>>()
    val closePeer=library.symbol("nk_webrtc_peer_close").reinterpret<CFunction<(ULong,ULong)->ULong>>()
    val close=library.symbol("nk_webrtc_close").reinterpret<CFunction<(ULong)->ULong>>()
    val encoded=library.symbol("nk_webrtc_write_encoded").reinterpret<CFunction<(ULong,ULong,CPointer<ByteVar>,ULong,CPointer<ByteVar>,ULong,ULong)->ULong>>()
    val writeAudio=library.symbol("nk_webrtc_write_audio").reinterpret<CFunction<(ULong,ULong,CPointer<ByteVar>,ULong,CPointer<FloatVar>,ULong,ULong)->ULong>>()
    val writeVideo=library.symbol("nk_webrtc_write_video").reinterpret<CFunction<(ULong,ULong,CPointer<ByteVar>,ULong,CPointer<ByteVar>,ULong,ULong,ULong)->ULong>>()
    val readAudio=library.symbol("nk_webrtc_read_audio").reinterpret<CFunction<(ULong,ULong,CPointer<ByteVar>,ULong,CPointer<ByteVar>?,ULong)->Long>>()
    val readVideo=library.symbol("nk_webrtc_read_video").reinterpret<CFunction<(ULong,ULong,CPointer<ByteVar>,ULong,CPointer<ByteVar>?,ULong)->Long>>()
    val rtp=library.symbol("nk_webrtc_read_rtp").reinterpret<CFunction<(ULong,ULong,CPointer<ByteVar>,ULong,CPointer<ByteVar>?,ULong)->Long>>()
    suspend fun await(job: ULong): String {
        if(job==0uL)throw rtcError("Limit","Native WebRTC job could not be reserved")
        try {
            while(true){
                currentCoroutineContext().ensureActive();val size=poll(job,null,0uL)
                if(size == -1L){delay(2);continue}
                if(size !in 1..1024*1024)throw rtcError("Backend","Invalid WebRTC job response")
                val bytes=ByteArray(size.toInt());val copied=bytes.usePinned{poll(job,it.addressOf(0),bytes.size.toULong())}
                check(copied==size){"WebRTC response changed during copy"};return bytes.decodeToString(throwOnInvalidSequence=true)
            }
        }finally{withContext(NonCancellable){cancel(job);while(release(job)==0)delay(2)}}
    }
}
internal actual suspend fun platformWebRtc(options: WebRtcRuntimeOptions): WebRtcDriver {
    val api=RtcApi(webRtcLibrary());val bytes=options.json().encodeToByteArray();val id=bytes.usePinned{api.open(it.addressOf(0),bytes.size.toULong())}
    if(id==0uL)throw rtcError("Limit","Native WebRTC runtime could not be reserved")
    val driver=NativeWebRtcDriver(api,id)
    try{driver.probe();currentCoroutineContext().ensureActive();return driver}catch(e: Throwable){withContext(NonCancellable){driver.closeAndJoin()};throw e}
}
private class NativeWebRtcDriver(private val api: RtcApi,id: ULong): WebRtcDriver {
    private val handle=atomic(id.toLong());private val closing=atomic<CompletableDeferred<Unit>?>(null)
    override var capabilities=WebRtcCapabilities("webrtc-rs/0.17.3+Opus+OpenH264",false,true,true,true,true,true,true)
        private set
    suspend fun probe() {
        val response=try {rtcReply(request("{\"op\":\"capabilities\"}")).jsonObject} catch (error: WebRtcException) {
            if(error.kind==WebRtcFailure.Configuration || error.kind==WebRtcFailure.Unavailable)return
            throw error
        }
        val modes=response["receiveModes"]?.jsonArray?.mapNotNull { item -> WebRtcReceiveMode.entries.firstOrNull{it.name.equals(item.jsonPrimitive.content,true)} }?.toSet() ?: return
        val codecs=response["decodedCodecs"]?.jsonArray?.mapNotNull { item -> WebRtcCodec.entries.firstOrNull{it.mimeType.equals(item.jsonPrimitive.content,true)} }?.toSet() ?: return
        if(WebRtcReceiveMode.Automatic !in modes)return
        capabilities=capabilities.copy(decodedCodecs=codecs,receiveModes=modes)
    }
    private fun id(): ULong = handle.value.takeIf{it!=0L}?.toULong()?:throw rtcClosed()
    override suspend fun request(json: String): String {
        val bytes=json.encodeToByteArray();val job=bytes.usePinned{api.request(id(),it.addressOf(0),bytes.size.toULong())}
        try{return api.await(job)}catch(e: CancellationException){if(Json.parseToJsonElement(json).jsonObject["op"]?.jsonPrimitive?.content=="peer")withContext(NonCancellable){closeAndJoin()};throw e}
    }
    override suspend fun poll(peer: Int): String {
        val current=id();val size=api.event(current,peer.toULong(),null,0uL)
        if(size==0L)return "null";if(size == -2L)return "{\"type\":\"closed\"}"
        if(size !in 1..1024*1024)throw rtcError("Limit","Invalid native event length")
        val bytes=ByteArray(maxOf(size.toInt(),65536));val copied=bytes.usePinned{api.event(current,peer.toULong(),it.addressOf(0),bytes.size.toULong())}
        if(copied==0L)return "null";if(copied !in 1..bytes.size.toLong())return "null";return bytes.decodeToString(endIndex=copied.toInt(),throwOnInvalidSequence=true)
    }
    override suspend fun closePeer(peer: Int){val current=handle.value;if(current!=0L){val job=api.closePeer(current.toULong(),peer.toULong());if(job!=0uL)rtcReply(api.await(job))}}
    override suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
        val done=CompletableDeferred<Unit>();if(!closing.compareAndSet(null,done)){checkNotNull(closing.value).await();return@withContext}
        try {val current=handle.getAndSet(0);if(current!=0L){val job=api.close(current.toULong());if(job!=0uL)rtcReply(api.await(job))};done.complete(Unit)}
        catch(e: Throwable){done.completeExceptionally(e)};done.await()
    }
    override suspend fun writeAudio(peer: Int,track: String,samples: FloatArray,channels: Int): Boolean {
        val name=track.encodeToByteArray();val job=name.usePinned{n->samples.usePinned{data->api.writeAudio(id(),peer.toULong(),n.addressOf(0),name.size.toULong(),data.addressOf(0),samples.size.toULong(),channels.toULong())}}
        return rtcReply(api.await(job)).let{it.toString()=="true"}
    }
    override suspend fun readAudio(peer: Int,track: String): WebRtcAudioBlock? {
        val name=track.encodeToByteArray();val bytes=ByteArray(32+5760*2*4)
        val size=name.usePinned{n->bytes.usePinned{data->api.readAudio(id(),peer.toULong(),n.addressOf(0),name.size.toULong(),data.addressOf(0),bytes.size.toULong())}}
        if(size==0L)return null;if(size !in 32..bytes.size.toLong())throw rtcError("Backend","Invalid native PCM response")
        val channels=bytes.u32(0);val rate=bytes.u32(4);val count=bytes.u32(24)
        if(channels !in 1..2||rate!=48000||count<0||count%channels!=0||size!=32L+count*4L)throw rtcError("Backend","Invalid native PCM block")
        val samples=FloatArray(count){Float.fromBits(bytes.u32(32+it*4))};if(samples.any{!it.isFinite()})throw rtcError("Backend","Native decoder returned non-finite PCM")
        return WebRtcAudioBlock(samples,channels,rate,bytes.u64(8),bytes.u64(16))
    }
    override suspend fun writeVideo(peer: Int,track: String,frame: VideoFrame) {
        val name=track.encodeToByteArray();val job=name.usePinned{n->frame.rgba.usePinned{data->api.writeVideo(id(),peer.toULong(),n.addressOf(0),name.size.toULong(),data.addressOf(0),frame.rgba.size.toULong(),frame.width.toULong(),frame.height.toULong())}}
        rtcReply(api.await(job))
    }
    override suspend fun readVideo(peer: Int,track: String): VideoFrame? {
        val name=track.encodeToByteArray();val current=id();val wanted=name.usePinned{api.readVideo(current,peer.toULong(),it.addressOf(0),name.size.toULong(),null,0uL)}
        if(wanted==0L)return null;if(wanted !in 20..(1920L*1920*4+16))throw rtcError("Backend","Invalid native RGBA response")
        val bytes=ByteArray(wanted.toInt());val size=name.usePinned{n->bytes.usePinned{data->api.readVideo(current,peer.toULong(),n.addressOf(0),name.size.toULong(),data.addressOf(0),bytes.size.toULong())}}
        if(size==0L||size>bytes.size)return null;if(size<16L)throw rtcError("Backend","Native video track is closed")
        val width=bytes.u32(0);val height=bytes.u32(4);if(width !in 1..1920||height !in 1..1920||size!=16L+width.toLong()*height*4)throw rtcError("Backend","Invalid native RGBA dimensions")
        return VideoFrame(width,height,bytes.copyOfRange(16,size.toInt()),0)
    }
    override suspend fun writeEncoded(peer: Int,track: String,bytes: ByteArray,durationNanos: Long) {
        val name=track.encodeToByteArray();val job=name.usePinned{n->bytes.usePinned{data->api.encoded(id(),peer.toULong(),n.addressOf(0),name.size.toULong(),data.addressOf(0),bytes.size.toULong(),durationNanos.toULong())}}
        rtcReply(api.await(job))
    }
    override suspend fun readRtp(peer: Int,track: String): WebRtcRtpPacket? {
        val name=track.encodeToByteArray();val bytes=ByteArray(65543);val size=name.usePinned{n->bytes.usePinned{data->api.rtp(id(),peer.toULong(),n.addressOf(0),name.size.toULong(),data.addressOf(0),bytes.size.toULong())}}
        if(size==0L)return null;if(size !in 20..bytes.size.toLong())throw rtcError("Backend","Invalid native RTP packet")
        return WebRtcRtpPacket(bytes.copyOfRange(8,size.toInt()),bytes.u64(0))
    }
}

private fun ByteArray.u32(at: Int): Int {var value=0;repeat(4){value=value or ((this[at+it].toInt() and 255) shl(it*8))};return value}
private fun ByteArray.u64(at: Int): Long {var value=0uL;repeat(8){value=value or ((this[at+it].toInt() and 255).toULong() shl(it*8))};return value.coerceAtMost(Long.MAX_VALUE.toULong()).toLong()}
