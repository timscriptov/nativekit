package com.mcal.webrtc

import com.mcal.audio.*
import com.mcal.capture.CameraPreview
import com.mcal.capture.CaptureSession
import com.mcal.capture.VideoFrame
import com.mcal.runtime.AsyncCloseable
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Owns its pumping job, track and any device it opened. Close waits for device/track teardown. */
public interface WebRtcMediaBinding: AsyncCloseable {
    public val track: WebRtcTrack
    public val failure: StateFlow<WebRtcException?>
}
private class MediaBinding(parent: CoroutineScope,override val track: WebRtcTrack,private val peer: WebRtcPeer,cleanup: suspend ()->Unit,pump: suspend ()->Unit): WebRtcMediaBinding {
    private val job=SupervisorJob(parent.coroutineContext[Job]);private val scope=CoroutineScope(parent.coroutineContext.minusKey(Job)+job)
    private val mutableFailure=MutableStateFlow<WebRtcException?>(null);override val failure: StateFlow<WebRtcException?> = mutableFailure.asStateFlow()
    @OptIn(DelicateCoroutinesApi::class,ExperimentalCoroutinesApi::class)
    private val runner=scope.launch(start=CoroutineStart.ATOMIC) {
        try{ensureActive();pump()}catch(e: CancellationException){throw e}catch(e: Throwable){mutableFailure.value=(e as? WebRtcException)?:rtcError("Device",e.message?:"WebRTC media binding failed")}
        finally {withContext(NonCancellable){try{cleanup()}finally{try{peer.removeTrack(track.id)}catch(_: Throwable){}}};job.cancel()}
    }
    override suspend fun closeAndJoin(){runner.cancelAndJoin()}
}
private fun owning(scope: CoroutineScope){requireNotNull(scope.coroutineContext[Job]){"WebRTC media needs an owning Job"};check(scope.isActive){"WebRTC media owner is inactive"}}
internal fun channelMatrix(input: Int,output: Int): PcmChannelMatrix = if(input<=2&&output<=2)PcmChannelMatrix.default(input,output)else PcmChannelMatrix(input,output,List(input*output){1.0/input})

/**
 * Opens the SDK microphone and sends Opus through an owned PCM track. Device IDs come from
 * AudioRuntime.devices. Rebind with another device ID to switch devices. A supplied runtime is borrowed.
 */
public suspend fun WebRtcPeer.sendMicrophone(scope: CoroutineScope,audio: AudioRuntime?=null,deviceId: String?=null): WebRtcMediaBinding {
    owning(scope);val runtime=audio?:AudioRuntime.open();var input: AudioInput?=null;var track: WebRtcTrack?=null
    try {
        val stream=runtime.openInput(AudioStreamOptions(deviceId=deviceId,sampleRate=48000,channels=2));input=stream
        val sender=addAudioTrack();track=sender;currentCoroutineContext().ensureActive();owning(scope)
        return MediaBinding(scope,sender,this,cleanup={try{stream.closeAndJoin()}finally{if(audio==null)runtime.closeAndJoin()}}) {
            val source=FloatArray(960*stream.format.channels);val output=FloatArray(1920)
            val converter=PcmConverter(stream.format,PcmFormat(48000,2),matrix=channelMatrix(stream.format.channels,2))
            while(currentCoroutineContext().isActive){val read=stream.read(source);if(read.skippedFrames>0)converter.reset();var consumed=0
                while(consumed<read.frames){currentCoroutineContext().ensureActive();val c=converter.process(source,output,inputOffsetFrames=consumed,inputFrames=read.frames-consumed);consumed+=c.consumedFrames
                    if(c.producedFrames>0){val block=output.copyOf(c.producedFrames*2);while(!writeAudio(sender.id,block,2)){delay(2)}}
                    check(c.consumedFrames>0||c.producedFrames>0){"PCM conversion did not progress"}
                }
            }
        }
    }catch(e: Throwable){withContext(NonCancellable){try{input?.closeAndJoin()}finally{try{track?.let{removeTrack(it.id)}}finally{if(audio==null)runtime.closeAndJoin()}}};throw e}
}
/** Plays a remote Opus track through SDK AudioOutput, including negotiated device resampling. */
public suspend fun WebRtcPeer.playAudio(scope: CoroutineScope,track: WebRtcTrack,audio: AudioRuntime?=null,deviceId: String?=null): WebRtcMediaBinding {
    owning(scope);require(!track.local&&track.kind==WebRtcTrackKind.Audio);val runtime=audio?:AudioRuntime.open();var output: AudioOutput?=null
    try{
        val stream=runtime.openOutput(AudioStreamOptions(deviceId=deviceId,sampleRate=48000,channels=2));output=stream;currentCoroutineContext().ensureActive();owning(scope)
        return MediaBinding(scope,track,this,cleanup={try{stream.closeAndJoin()}finally{if(audio==null)runtime.closeAndJoin()}}){
            val converted=FloatArray(960*stream.format.channels);var converter: PcmConverter?=null;var format: PcmFormat?=null;var dropped=0L
            while(currentCoroutineContext().isActive){val block=readAudio(track.id);if(block==null){delay(2);continue};val source=PcmFormat(block.sampleRate,block.channels)
                if(format!=source){format=source;converter=PcmConverter(source,stream.format,matrix=channelMatrix(source.channels,stream.format.channels))}
                if(block.droppedFrames!=dropped){converter!!.reset();dropped=block.droppedFrames}
                var consumed=0;val frames=block.samples.size/block.channels
                while(consumed<frames){val c=converter!!.process(block.samples,converted,inputOffsetFrames=consumed,inputFrames=frames-consumed);consumed+=c.consumedFrames
                    if(c.producedFrames>0)stream.writeFully(converted,frames=c.producedFrames)
                    check(c.consumedFrames>0||c.producedFrames>0){"PCM conversion did not progress"}
                }
            }
        }
    }catch(e: Throwable){withContext(NonCancellable){try{output?.closeAndJoin()}finally{if(audio==null)runtime.closeAndJoin()}};throw e}
}
/** The preview is an SDK camera device. Its latest-frame StateFlow bounds work while encoding. */
public suspend fun WebRtcPeer.sendCamera(scope: CoroutineScope,preview: CameraPreview,options: WebRtcVideoOptions=WebRtcVideoOptions(),ownPreview: Boolean=true): WebRtcMediaBinding =
    sendFrames(scope,combine(preview.frame,preview.error){frame,error->if(error!=null)throw rtcError("Device",error);frame},options){if(ownPreview)preview.closeAndJoin()}
/** Binding an SDK capture session preserves the session's lifecycle/permission policy. */
public suspend fun WebRtcPeer.sendCapture(scope: CoroutineScope,session: CaptureSession,options: WebRtcVideoOptions=WebRtcVideoOptions(),ownSession: Boolean=false): WebRtcMediaBinding =
    sendFrames(scope,combine(session.frames,session.state){frame,state->
        if(state.phase==com.mcal.capture.CapturePhase.Failed)throw rtcError("Device",state.error?.message?:"SDK camera failed")
        if(state.phase==com.mcal.capture.CapturePhase.Closed)throw rtcClosed();frame
    },options){if(ownSession)session.shutdown()}
private suspend fun WebRtcPeer.sendFrames(scope: CoroutineScope,frames: Flow<VideoFrame?>,options: WebRtcVideoOptions,cleanup: suspend ()->Unit): WebRtcMediaBinding {
    owning(scope);val track=addVideoTrack(options)
    try{currentCoroutineContext().ensureActive();owning(scope);return MediaBinding(scope,track,this,cleanup){frames.filterNotNull().collect{frame->writeVideo(track.id,fitFrame(frame,options))}}}
    catch(e: Throwable){withContext(NonCancellable){try{cleanup()}finally{removeTrack(track.id)}};throw e}
}
/** Bounded nearest-neighbor camera adaptation; no platform/application image adapter is needed. */
internal fun fitFrame(frame: VideoFrame,options: WebRtcVideoOptions): VideoFrame {
    require(frame.width in 1..1920&&frame.height in 1..1920&&frame.rgba.size.toLong()==frame.width.toLong()*frame.height*4){"Capture must supply owned RGBA pixels"}
    val width=options.width and -2;val height=options.height and -2;require(width>0&&height>0)
    if(frame.width==width&&frame.height==height)return frame
    val pixels=ByteArray(width*height*4)
    repeat(height){y->repeat(width){x->val source=((y.toLong()*frame.height/height).toInt()*frame.width+(x.toLong()*frame.width/width).toInt())*4;val at=(y*width+x)*4;repeat(4){pixels[at+it]=frame.rgba[source+it]}}}
    return VideoFrame(width,height,pixels,frame.serial)
}
