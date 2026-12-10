package com.mcal.webrtc

import com.mcal.audio.*
import com.mcal.capture.*
import com.mcal.runtime.AsyncCloseable
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal interface SdkRtcDevice: AsyncCloseable {suspend fun select(device: String)}
internal suspend fun sdkRtcDevices(capture: CaptureOwner?): List<WebRtcDevice> {
    val audio=AudioRuntime.open()
    try {
        val catalog=audio.devices().devices.flatMap {d->buildList {
            if(d.input)add(WebRtcDevice(d.id,d.name,"audioinput",""));if(d.output)add(WebRtcDevice(d.id,d.name,"audiooutput",""))
        }}.take(254).toMutableList()
        if(capture?.capabilities?.let{it.photo||it.video}==true){catalog.add(WebRtcDevice("front","Front camera","videoinput",""));if(capture.capabilities.flip)catalog.add(WebRtcDevice("rear","Rear camera","videoinput",""))}
        return catalog
    }finally{withContext(NonCancellable){audio.closeAndJoin()}}
}
internal suspend fun openSdkMicrophone(scope: CoroutineScope,peer: WebRtcPeer,track: WebRtcTrack,device: String?,failed: (Throwable)->Unit): SdkRtcDevice {
    val runtime=AudioRuntime.open();val binding=SdkMicrophone(scope,peer,track,runtime,failed)
    try{binding.open(device);return binding}catch(e: Throwable){withContext(NonCancellable){binding.closeAndJoin()};throw e}
}
private class SdkMicrophone(private val scope: CoroutineScope,private val peer: WebRtcPeer,private val track: WebRtcTrack,private val runtime: AudioRuntime,private val failed: (Throwable)->Unit): SdkRtcDevice {
    private val gate=Mutex();private var input: AudioInput?=null;private var pump: Job?=null;private var closed=false
    suspend fun open(device: String?)=gate.withLock{check(!closed);start(device)}
    private suspend fun start(device: String?) {
        val stream=runtime.openInput(AudioStreamOptions(deviceId=device,sampleRate=48000,channels=2));input=stream
        pump=scope.launch {
            try {
                val source=FloatArray(960*stream.format.channels);val output=FloatArray(1920)
                val converter=PcmConverter(stream.format,PcmFormat(48000,2),matrix=channelMatrix(stream.format.channels,2))
                while(isActive){val read=stream.read(source);if(read.skippedFrames>0)converter.reset();var consumed=0
                    while(consumed<read.frames){ensureActive();val c=converter.process(source,output,inputOffsetFrames=consumed,inputFrames=read.frames-consumed);consumed+=c.consumedFrames
                        if(c.producedFrames>0){val block=output.copyOf(c.producedFrames*2);while(!peer.writeAudio(track.id,block,2))delay(2)}
                        check(c.consumedFrames>0||c.producedFrames>0){"PCM conversion did not progress"}
                    }
                }
            }catch(e: CancellationException){throw e}catch(e: Throwable){failed(e)}
            finally{withContext(NonCancellable){stream.closeAndJoin()}}
        }
    }
    override suspend fun select(device: String)=gate.withLock {
        if(closed)throw rtcClosed();pump?.cancelAndJoin();pump=null;input?.closeAndJoin();input=null;start(device)
    }
    override suspend fun closeAndJoin(): Unit=withContext(NonCancellable){gate.withLock{if(closed)return@withLock;closed=true;try{pump?.cancelAndJoin();input?.closeAndJoin()}finally{pump=null;input=null;runtime.closeAndJoin()}}}
}
internal suspend fun openSdkCamera(scope: CoroutineScope,peer: WebRtcPeer,track: WebRtcTrack,owner: CaptureOwner?,rear: Boolean,options: WebRtcVideoOptions,failed: (Throwable)->Unit): SdkRtcDevice {
    val capture=owner?:throw rtcError("Configuration","A camera track needs an SDK window CaptureOwner or explicit capture owner")
    val session=capture.bind(CaptureConfiguration(setOf(CaptureUseCase.Preview),rearCamera=rear))
    var pump: Job?=null
    try{
        val reader=scope.launch {
            try{combine(session.frames,session.state){frame,state->
                if(state.phase==CapturePhase.Failed)throw rtcError(if(state.error?.code==CaptureErrorCode.PermissionDenied||state.error?.code==CaptureErrorCode.PermissionBlocked)"PermissionDenied"else"Device",state.error?.message?:"SDK camera failed")
                if(state.phase==CapturePhase.Closed)throw rtcClosed();frame
            }.collect{frame->if(frame!=null)peer.writeVideo(track.id,fitFrame(frame,options))}}
            catch(e: CancellationException){throw e}catch(e: Throwable){failed(e)}
            finally{withContext(NonCancellable){session.shutdown()}}
        }
        pump=reader
        return object: SdkRtcDevice {
            private val gate=Mutex();private var closed=false
            override suspend fun select(device: String)=gate.withLock {if(closed)throw rtcClosed();session.switchCamera(when(device){"rear","environment"->true;"front","user"->false;else->throw rtcError("Configuration","SDK camera device must be front or rear")})}
            override suspend fun closeAndJoin(): Unit=withContext(NonCancellable){gate.withLock{if(closed)return@withLock;closed=true;try{reader.cancelAndJoin()}finally{session.shutdown()}}}
        }
    }catch(e: Throwable){withContext(NonCancellable){pump?.cancelAndJoin();session.shutdown()};throw e}
}
