@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.webrtc

import com.mcal.capture.VideoFrame
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.khronos.webgl.*
import kotlin.js.*

private external interface RtcAudio: JsAny {val samples: Float32Array;val channels: Int;val sampleRate: Int;val timestampNanos: String;val droppedFrames: Int;val lease: JsAny}
private external interface RtcFrame: JsAny {val width: Int;val height: Int;val rgba: Uint8Array;val timestampNanos: String;val error: String?;val lease: JsAny}
private external interface RtcBridge: JsAny {
    fun capabilities(): String
    fun request(json: String): Promise<JsString>
    fun poll(peer: Int): String
    fun reserve(peer: Int,track: String,bytes: Int): JsAny?
    fun release(lease: JsAny)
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
    override val capabilities: WebRtcCapabilities = Json.parseToJsonElement(bridge.capabilities()).jsonObject.let { info ->
        val codecs=info.getValue("decodedCodecs").jsonArray.mapNotNull { item -> WebRtcCodec.entries.firstOrNull{it.mimeType.equals(item.jsonPrimitive.content,true)} }.toSet()
        val modes=info.getValue("receiveModes").jsonArray.mapNotNull { item -> WebRtcReceiveMode.entries.firstOrNull{it.name.equals(item.jsonPrimitive.content,true)} }.toSet()
        WebRtcCapabilities("RTCPeerConnection",true,true,true,true,true,false,false,codecs,modes)
    }
    override suspend fun request(json: String): String {
        try{return bridge.request(json).await().toString()}catch(e: CancellationException){
            if(Json.parseToJsonElement(json).jsonObject["op"]?.jsonPrimitive?.content=="peer")withContext(NonCancellable){bridge.close().await()};throw e
        }
    }
    override suspend fun poll(peer: Int): String = bridge.poll(peer)
    override suspend fun closePeer(peer: Int){bridge.closePeer(peer).await()}
    override suspend fun closeAndJoin(){bridge.close().await()}
    override suspend fun writeAudio(peer: Int,track: String,samples: FloatArray,channels: Int): Boolean {
        val lease=bridge.reserve(peer,track,samples.size*4)?:return false
        try { val data=Float32Array(samples.size);repeat(samples.size){data[it]=samples[it]};return bridge.writeAudio(peer,track,data,channels) }
        finally {bridge.release(lease)}
    }
    override suspend fun readAudio(peer: Int,track: String): WebRtcAudioBlock? {
        val data=bridge.readAudio(peer,track)?:return null
        try {
            if(data.channels !in 1..2||data.samples.length>9600||data.samples.length%data.channels!=0)throw rtcError("Limit","Invalid browser PCM block")
            return WebRtcAudioBlock(FloatArray(data.samples.length){data.samples[it]},data.channels,data.sampleRate,data.timestampNanos.toLong(),data.droppedFrames.toLong())
        } finally {bridge.release(data.lease)}
    }
    override suspend fun writeVideo(peer: Int,track: String,frame: VideoFrame) {
        val lease=bridge.reserve(peer,track,frame.rgba.size*2)?:throw rtcError("Limit","WebRTC media buffer budget exceeded")
        try {val data=Uint8Array(frame.rgba.size);repeat(frame.rgba.size){data[it]=frame.rgba[it]};bridge.writeVideo(peer,track,data,frame.width,frame.height)}
        finally {bridge.release(lease)}
    }
    override suspend fun readVideo(peer: Int,track: String): VideoFrame? {
        val frame=bridge.readVideo(peer,track)?:return null
        frame.error?.let {throw rtcError("Limit",it)}
        try {
            if(frame.width !in 1..1920||frame.height !in 1..1920||frame.rgba.length.toLong()!=frame.width.toLong()*frame.height*4)throw rtcError("Limit","Invalid browser RGBA frame")
            return VideoFrame(frame.width,frame.height,ByteArray(frame.rgba.length){frame.rgba[it].toByte()},0)
        } finally {bridge.release(frame.lease)}
    }
    override suspend fun writeEncoded(peer: Int,track: String,bytes: ByteArray,durationNanos: Long): Unit = throw rtcError("Unavailable","Browser encoded-frame ingress requires a negotiated insertable-stream codec backend")
    override suspend fun readRtp(peer: Int,track: String): WebRtcRtpPacket? = throw rtcError("Unavailable","Browser does not expose decrypted RTP packets")
}
