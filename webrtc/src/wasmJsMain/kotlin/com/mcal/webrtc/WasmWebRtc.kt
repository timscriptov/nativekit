@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.webrtc

import com.mcal.capture.VideoFrame
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.khronos.webgl.*
import kotlin.js.*

private external interface RtcAudio: JsAny {val samples: Float32Array;val channels: Int;val sampleRate: Int;val timestampNanos: String;val droppedFrames: Int}
private external interface RtcFrame: JsAny {val width: Int;val height: Int;val rgba: Uint8Array;val timestampNanos: String}
private external interface RtcBridge: JsAny {
    fun request(json: String): Promise<JsString>
    fun poll(peer: Int): String
    fun writeAudio(peer: Int,track: String,samples: Float32Array,channels: Int): Boolean
    fun readAudio(peer: Int,track: String): RtcAudio?
    fun writeVideo(peer: Int,track: String,rgba: Uint8Array,width: Int,height: Int)
    fun readVideo(peer: Int,track: String): RtcFrame?
    fun closePeer(peer: Int): Promise<JsAny?>
    fun close(): Promise<JsAny?>
}
private external interface RtcModule: JsAny {fun openWebRtc(options: String): Promise<RtcBridge>}
private fun importRtc(): Promise<RtcModule> = js("import(/* webpackIgnore: true */ new URL('nativekit/webrtc/nativekit-webrtc.mjs', globalThis.document?.baseURI || globalThis.location.href).href)")
internal actual suspend fun platformWebRtc(options: WebRtcRuntimeOptions): WebRtcDriver {
    val module=importRtc().await();val bridge=withContext(NonCancellable){module.openWebRtc(options.json()).await()}
    try {currentCoroutineContext().ensureActive();return WasmWebRtcDriver(bridge)}
    catch(e: Throwable){withContext(NonCancellable){bridge.close().await()};throw e}
}
private class WasmWebRtcDriver(private val bridge: RtcBridge): WebRtcDriver {
    override val capabilities=WebRtcCapabilities("RTCPeerConnection",true,true,true,true,true,false,false)
    override suspend fun request(json: String): String {
        try{return bridge.request(json).await().toString()}catch(e: CancellationException){
            if(Json.parseToJsonElement(json).jsonObject["op"]?.jsonPrimitive?.content=="peer")withContext(NonCancellable){bridge.close().await()};throw e
        }
    }
    override suspend fun poll(peer: Int): String = bridge.poll(peer)
    override suspend fun closePeer(peer: Int){bridge.closePeer(peer).await()}
    override suspend fun closeAndJoin(){bridge.close().await()}
    override suspend fun writeAudio(peer: Int,track: String,samples: FloatArray,channels: Int): Boolean {
        val data=Float32Array(samples.size);repeat(samples.size){data[it]=samples[it]};return bridge.writeAudio(peer,track,data,channels)
    }
    override suspend fun readAudio(peer: Int,track: String): WebRtcAudioBlock? {
        val data=bridge.readAudio(peer,track)?:return null
        if(data.channels !in 1..2||data.samples.length>9600||data.samples.length%data.channels!=0)throw rtcError("Limit","Invalid browser PCM block")
        return WebRtcAudioBlock(FloatArray(data.samples.length){data.samples[it]},data.channels,data.sampleRate,data.timestampNanos.toLong(),data.droppedFrames.toLong())
    }
    override suspend fun writeVideo(peer: Int,track: String,frame: VideoFrame) {
        val data=Uint8Array(frame.rgba.size);repeat(frame.rgba.size){data[it]=frame.rgba[it]};bridge.writeVideo(peer,track,data,frame.width,frame.height)
    }
    override suspend fun readVideo(peer: Int,track: String): VideoFrame? {
        val frame=bridge.readVideo(peer,track)?:return null
        if(frame.width !in 1..1920||frame.height !in 1..1920||frame.rgba.length.toLong()!=frame.width.toLong()*frame.height*4)throw rtcError("Limit","Invalid browser RGBA frame")
        return VideoFrame(frame.width,frame.height,ByteArray(frame.rgba.length){frame.rgba[it].toByte()},0)
    }
    override suspend fun writeEncoded(peer: Int,track: String,bytes: ByteArray,durationNanos: Long): Unit = throw rtcError("Unavailable","Browser encoded-frame ingress requires a negotiated insertable-stream codec backend")
    override suspend fun readRtp(peer: Int,track: String): WebRtcRtpPacket? = throw rtcError("Unavailable","Browser does not expose decrypted RTP packets")
}
