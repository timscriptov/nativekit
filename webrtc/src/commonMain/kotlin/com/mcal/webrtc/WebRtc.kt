package com.mcal.webrtc

import com.mcal.runtime.AsyncCloseable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

public enum class WebRtcFailure { Configuration, PermissionDenied, Device, Unavailable, ActivationRequired, Closed, Limit, Timeout, Backend }
public class WebRtcException(public val kind: WebRtcFailure, message: String) : IllegalStateException(message)
public enum class WebRtcTrackKind { Audio, Video }
public enum class WebRtcDescriptionType { Offer, Answer, Pranswer, Rollback }
public data class WebRtcDescription(public val type: WebRtcDescriptionType, public val sdp: String) {
    init { require(sdp.length<=1024*1024 && '\u0000' !in sdp) }
    override fun toString(): String = "WebRtcDescription(type=$type, length=${sdp.length})"
}
/** Credentials are deliberately omitted from toString. No default/public STUN service is used. */
public class WebRtcIceServer(urls: List<String>, public val username: String = "", public val credential: String = "") {
    public val urls: List<String> = urls.toList()
    init {
        require(this.urls.size in 1..16 && this.urls.all { it.length in 1..4096 && '\u0000' !in it &&
            (it.startsWith("stun:") || it.startsWith("stuns:") || it.startsWith("turn:") || it.startsWith("turns:")) })
        require(username.length<=4096 && credential.length<=4096 && '\u0000' !in username && '\u0000' !in credential)
    }
    override fun toString(): String = "WebRtcIceServer(urlCount=${urls.size})"
}
public data class WebRtcIceCandidate(public val candidate: String, public val sdpMid: String? = null, public val sdpMLineIndex: Int? = null, public val usernameFragment: String? = null) {
    init { require(candidate.length<=16384 && '\u0000' !in candidate); require(sdpMid==null || sdpMid.length<=256); require(sdpMLineIndex==null || sdpMLineIndex in 0..65535);require(usernameFragment==null || usernameFragment.length<=256) }
    override fun toString(): String = "WebRtcIceCandidate(length=${candidate.length}, mLine=$sdpMLineIndex)"
}
public enum class WebRtcReceiveMode { Automatic, Decoded, Rtp }
public class WebRtcConfiguration(iceServers: List<WebRtcIceServer> = emptyList(), public val relayOnly: Boolean = false, public val receiveMode: WebRtcReceiveMode = WebRtcReceiveMode.Automatic) {
    public val iceServers: List<WebRtcIceServer> = iceServers.toList()
    init { require(this.iceServers.size<=32) }
    override fun toString(): String = "WebRtcConfiguration(serverCount=${iceServers.size}, relayOnly=$relayOnly)"
}
public data class WebRtcRuntimeOptions(
    public val maximumPeers: Int = 8,
    public val maximumTracksPerPeer: Int = 8,
    public val eventCapacity: Int = 128,
    public val operationTimeoutMillis: Long = 30_000,
    public val maximumEncodedFrameBytes: Int = 4*1024*1024,
    public val maximumBufferBytes: Int = 256*1024*1024,
) {
    init { require(maximumPeers in 1..64 && maximumTracksPerPeer in 1..32 && eventCapacity in 8..4096);require(operationTimeoutMillis in 100..300_000 && maximumEncodedFrameBytes in 1024..16*1024*1024 && maximumBufferBytes in 1024*1024..1024*1024*1024) }
}
public data class WebRtcCapabilities(public val backend: String, public val deviceCapture: Boolean, public val pcmInput: Boolean, public val pcmOutput: Boolean, public val rgbaInput: Boolean, public val rgbaOutput: Boolean, public val encodedInput: Boolean, public val rtpOutput: Boolean, public val decodedCodecs: Set<WebRtcCodec> = emptySet(), public val receiveModes: Set<WebRtcReceiveMode> = setOf(WebRtcReceiveMode.Automatic))
/** Values follow the W3C state names so new states do not break older clients. */
public data class WebRtcState(public val connection: String="new", public val ice: String="new", public val gathering: String="new", public val signaling: String="stable", public val failure: WebRtcException?=null)
public data class WebRtcDevice(public val id: String, public val label: String, public val kind: String, public val group: String)
public data class WebRtcTrack(public val id: String, public val kind: WebRtcTrackKind, public val local: Boolean, public val label: String)
public sealed interface WebRtcEvent {
    /** Null marks end-of-candidates; pass it to the remote peer as well. */
    public data class Ice(public val candidate: WebRtcIceCandidate?) : WebRtcEvent
    public data object NegotiationNeeded : WebRtcEvent
    public data class Track(public val track: WebRtcTrack) : WebRtcEvent
    public data class TrackEnded(public val trackId: String) : WebRtcEvent
    public data class Failed(public val error: WebRtcException) : WebRtcEvent
}
public data class WebRtcVideoOptions(public val width: Int=1280, public val height: Int=720, public val frameRate: Int=30) {
    init {require(width in 1..1920 && height in 1..1920 && width.toLong()*height<=1920L*1920 && frameRate in 1..60)}
}
/** One complete encoded access unit. Opus uses 48kHz; VP8/H264 use 90kHz RTP clocks. */
public enum class WebRtcCodec(public val mimeType: String, public val clockRate: Int) { Opus("audio/opus",48000), VP8("video/VP8",90000), H264("video/H264",90000) }
/** An owned decrypted RTP packet; payload is still codec-compressed and includes the RTP header. */
public data class WebRtcAudioBlock(public val samples: FloatArray, public val channels: Int, public val sampleRate: Int, public val timestampNanos: Long, public val droppedFrames: Long)
public data class WebRtcRtpPacket(public val bytes: ByteArray, public val droppedPackets: Long)

/**
 * Owns every peer and its native jobs. Scope cancellation releases all transports/devices.
 * Signaling transport belongs to the caller: exchange descriptions and ICE using your own server.
 */
public interface WebRtcRuntime : AsyncCloseable {
    public val capabilities: WebRtcCapabilities
    public suspend fun devices(): List<WebRtcDevice>
    public suspend fun createPeer(configuration: WebRtcConfiguration = WebRtcConfiguration()): WebRtcPeer
    public companion object {
        public suspend fun open(scope: CoroutineScope, options: WebRtcRuntimeOptions = WebRtcRuntimeOptions(), captureOwner: com.mcal.capture.CaptureOwner? = null): WebRtcRuntime = openOwnedWebRtc(scope,options,captureOwner)
    }
}
public interface WebRtcPeer : AsyncCloseable {
    public val state: StateFlow<WebRtcState>
    /** Single-consumer, bounded signaling events. Overflow fails and closes the peer instead of losing ICE. */
    public val events: Flow<WebRtcEvent>
    public suspend fun createOffer(iceRestart: Boolean = false): WebRtcDescription
    public suspend fun createAnswer(): WebRtcDescription
    public suspend fun setLocalDescription(description: WebRtcDescription): WebRtcDescription?
    public suspend fun setRemoteDescription(description: WebRtcDescription)
    public suspend fun addIceCandidate(candidate: WebRtcIceCandidate?)
    /** Requests fresh ICE credentials. Exchange the next offer/answer through the signaling service. */
    public suspend fun restartIce()
    /** A bounded JSON W3C-style statistics report; does not include SDP or TURN credentials. */
    public suspend fun statistics(): String
    public suspend fun addDeviceTrack(kind: WebRtcTrackKind, deviceId: String?=null, rearCamera: Boolean=false, video: WebRtcVideoOptions=WebRtcVideoOptions()): WebRtcTrack
    public suspend fun addAudioTrack(): WebRtcTrack
    public suspend fun addVideoTrack(options: WebRtcVideoOptions=WebRtcVideoOptions()): WebRtcTrack
    public suspend fun addEncodedTrack(codec: WebRtcCodec): WebRtcTrack
    public suspend fun removeTrack(trackId: String)
    public suspend fun setTrackEnabled(trackId: String, enabled: Boolean)
    public suspend fun selectDevice(trackId: String, deviceId: String)
    /** Call from a browser user action before PCM audio playback/capture. */
    public suspend fun activate(): Boolean
    /** 48kHz interleaved Float32, one/two channels, up to 100ms. False applies backpressure.
     * Input is borrowed until this call returns; do not mutate it during the call.
     * The backend admits and copies accepted input before retaining it for asynchronous work.
     */
    public suspend fun writeAudio(trackId: String, samples: FloatArray, channels: Int): Boolean
    /** Latest bounded PCM receive block, or null until audio is available. */
    public suspend fun readAudio(trackId: String): WebRtcAudioBlock?
    /** Borrows pixels until return; asynchronous backend work retains an admitted, independent copy. */
    public suspend fun writeVideo(trackId: String, frame: com.mcal.capture.VideoFrame)
    /** Latest decoded remote video frame; null while no frame is ready. */
    public suspend fun readVideo(trackId: String): com.mcal.capture.VideoFrame?
    /** Borrows bytes until return; do not mutate them while this call is active. */
    public suspend fun writeEncoded(trackId: String, bytes: ByteArray, durationNanos: Long)
    /** Bounded native RTP receive queue, newest packets retained on overflow. Null means no packet yet. */
    public suspend fun readRtp(trackId: String): WebRtcRtpPacket?
}
/** Input writes must reserve their backend budget before allocating an ownership copy.
 * Borrowed input must be consumed/copied before the first suspension and never retained.
 * The owner serializes peer operations before calling these methods, without eager media copies.
 */
internal interface WebRtcDriver : AsyncCloseable {
    val capabilities: WebRtcCapabilities
    suspend fun request(json: String): String
    suspend fun poll(peer: Int): String
    suspend fun closePeer(peer: Int)
    suspend fun writeAudio(peer: Int, track: String, samples: FloatArray, channels: Int): Boolean
    suspend fun readAudio(peer: Int, track: String): WebRtcAudioBlock?
    suspend fun writeVideo(peer: Int, track: String, frame: com.mcal.capture.VideoFrame)
    suspend fun readVideo(peer: Int, track: String): com.mcal.capture.VideoFrame?
    suspend fun writeEncoded(peer: Int, track: String, bytes: ByteArray, durationNanos: Long)
    suspend fun readRtp(peer: Int, track: String): WebRtcRtpPacket?
}
internal expect suspend fun platformWebRtc(options: WebRtcRuntimeOptions): WebRtcDriver
