@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.capture.apple

import com.mcal.capture.*
import kotlinx.cinterop.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import platform.AVFoundation.*
import platform.AVFAudio.*
import platform.CoreAudioTypes.*
import platform.CoreFoundation.*
import platform.CoreMedia.*
import platform.CoreVideo.*
import platform.Foundation.*
import platform.darwin.NSObject
import platform.darwin.NSObjectProtocol
import kotlin.math.roundToLong

private class OwnedSample(val value:CMSampleBufferRef):AutoCloseable {
    private var closed=false
    init {CFRetain(value)}
    override fun close(){if(!closed){closed=true;CFRelease(value)}}
}
private fun nanoseconds(time:CValue<CMTime>):Long {
    val seconds=CMTimeGetSeconds(time)
    if(!seconds.isFinite()||seconds<0||seconds>Long.MAX_VALUE/1e9)throw CaptureException(CaptureErrorCode.Device,"Capture clock timestamp is invalid")
    return (seconds*1e9).roundToLong()
}
private fun duration(sample:CMSampleBufferRef,audio:CaptureAudioFormat?):Long {
    val native=CMTimeGetSeconds(CMSampleBufferGetDuration(sample))
    if(native.isFinite()&&native>=0)return (native*1e9).roundToLong()
    return if(audio!=null)(CMSampleBufferGetNumSamples(sample).toDouble()/audio.rate*1e9).roundToLong() else 0L
}

private class CaptureDelegate(
    private val audio:Boolean,private val generation:Long,
    private val output:(CMSampleBufferRef,Boolean,Long)->Unit,
):NSObject(),AVCaptureVideoDataOutputSampleBufferDelegateProtocol,AVCaptureAudioDataOutputSampleBufferDelegateProtocol {
    override fun captureOutput(captureOutput:AVCaptureOutput,didOutputSampleBuffer:CMSampleBufferRef?,fromConnection:AVCaptureConnection) {
        didOutputSampleBuffer?.let { output(it,audio,generation) }
    }
}

/** All mutable AVFoundation/file state belongs to queue.native, including delegate callbacks. */
internal class AppleCaptureBackend(
    private val queue:AppleCaptureQueue,
    private val kind:CaptureKind?,
    private val rear:Boolean,
    private val resource:String,
    private val outputPath:String?,
    private val resultPath:String?,
    private val acceptsSamples:()->Boolean,
    private val isCancelled:()->Boolean,
    private val onFrame:(VideoFrame)->Unit,
    private val onProgress:(ClipProgress)->Unit,
    private val onError:(Throwable)->Unit,
    private val onFinished:(Result<RecordedClip>)->Unit,
) {
    private val session=AVCaptureSession()
    private var videoOutput:AVCaptureVideoDataOutput?=null
    private var audioOutput:AVCaptureAudioDataOutput?=null
    private var audioInput:AVCaptureDeviceInput?=null
    private var writer:AVAssetWriter?=null
    private var videoWriter:AVAssetWriterInput?=null
    private var audioWriter:AVAssetWriterInput?=null
    private var output:AppleCaptureOutput?=null
    private var finishingAsset:AVURLAsset?=null
    private var firstVideo:OwnedSample?=null
    private var firstAudio:OwnedSample?=null
    private var audioFormat:CaptureAudioFormat?=null
    private val clock=AppleCaptureClock()
    private val waveform=CaptureWaveform()
    private var serial=0L
    private var lastPeak=0
    private var segmentReady=false
    private var closing=false
    private var finishing=false
    private var committed=false
    private var writerFinishIssued=false
    private val closeDone=CompletableDeferred<Unit>()
    private val notifications=ArrayList<NSObjectProtocol>()
    private var audioGeneration=0L
    private var videoGeneration=0L
    private val retiredDelegates=ArrayList<CaptureDelegate>()
    private var videoDelegate:CaptureDelegate?=null
    private var audioDelegate:CaptureDelegate?=null
    private fun sampleCallback(sample:CMSampleBufferRef,audio:Boolean,generation:Long) {
        if(closing||finishing||generation!=(if(audio)audioGeneration else videoGeneration))return
        try{this.sample(sample,audio)}catch(error:Throwable){onError(error)}
    }
    private fun retireAudioDelegate() {
        audioGeneration++
        val old=audioDelegate;audioDelegate=null
        if(old!=null){retiredDelegates.add(old);queue.post{retiredDelegates.remove(old)}}
    }
    private fun retireVideoDelegate() {
        videoGeneration++
        val old=videoDelegate;videoDelegate=null
        if(old!=null){retiredDelegates.add(old);queue.post{retiredDelegates.remove(old)}}
    }
    private fun attachVideoDelegate(output:AVCaptureVideoDataOutput) {
        val delegate=CaptureDelegate(false,++videoGeneration,::sampleCallback)
        videoDelegate=delegate;output.setSampleBufferDelegate(delegate,queue.native)
    }
    private fun hostTime(value:CValue<CMTime>):CValue<CMTime> {
        val clock=session.masterClock ?: throw CaptureException(CaptureErrorCode.Device,"Capture session clock unavailable")
        return CMSyncConvertTime(value,clock,CMClockGetHostTimeClock())
    }
    private fun timestamp(sample:CMSampleBufferRef):Long=nanoseconds(hostTime(CMSampleBufferGetPresentationTimeStamp(sample)))
    fun start(audio:Boolean,paused:Boolean) {
        check(!closing)
        useBorrowedApplicationAudioSession(session)
        session.beginConfiguration()
        try {
            if(kind!=CaptureKind.VOICE) {
                val devices=AVCaptureDevice.devicesWithMediaType(AVMediaTypeVideo).filterIsInstance<AVCaptureDevice>()
                val camera=devices.firstOrNull{it.position==(if(rear)AVCaptureDevicePositionBack else AVCaptureDevicePositionFront)}
                    ?: (if(rear)devices.lastOrNull()else devices.firstOrNull())
                    ?: AVCaptureDevice.defaultDeviceWithMediaType(AVMediaTypeVideo)
                    ?: throw CaptureException(CaptureErrorCode.Unsupported,"Camera device unavailable")
                val input=deviceInput(camera)
                if(!session.canAddInput(input))throw CaptureException(CaptureErrorCode.Configuration,"Camera input cannot be attached")
                session.addInput(input)
                val output=AVCaptureVideoDataOutput()
                output.videoSettings=mapOf(cfString(kCVPixelBufferPixelFormatTypeKey) to kCVPixelFormatType_32BGRA)
                output.alwaysDiscardsLateVideoFrames=true
                attachVideoDelegate(output)
                if(!session.canAddOutput(output))throw CaptureException(CaptureErrorCode.Configuration,"Camera output cannot be attached")
                session.addOutput(output);videoOutput=output
                output.connectionWithMediaType(AVMediaTypeVideo)?.let(::orientCaptureConnection)
                if(session.canSetSessionPreset(AVCaptureSessionPreset1280x720))session.sessionPreset=AVCaptureSessionPreset1280x720
                else if(session.canSetSessionPreset(AVCaptureSessionPreset640x480))session.sessionPreset=AVCaptureSessionPreset640x480
                else if(session.canSetSessionPreset(AVCaptureSessionPresetMedium))session.sessionPreset=AVCaptureSessionPresetMedium
            }
            if(audio)addAudio()
        }finally{session.commitConfiguration()}
        clock.pause(paused)
        val center=NSNotificationCenter.defaultCenter
        notifications+=center.addObserverForName(AVCaptureSessionRuntimeErrorNotification,session,null){notification->
            val error=notification?.userInfo?.get(AVCaptureSessionErrorKey) as? NSError
            queue.post{if(!closing&&!finishing)onError(CaptureException(CaptureErrorCode.Device,error?.localizedDescription?:"Capture device failed"))}
        }
        notifications+=center.addObserverForName(AVCaptureSessionWasInterruptedNotification,session,null){
            queue.post{if(!closing&&!finishing)onError(CaptureException(CaptureErrorCode.Interrupted,"Capture session was interrupted"))}
        }
        if(kind!=CaptureKind.VOICE||audio)session.startRunning()
    }
    private fun deviceInput(device:AVCaptureDevice):AVCaptureDeviceInput=memScoped {
        val error=alloc<ObjCObjectVar<NSError?>>();error.value=null
        AVCaptureDeviceInput.deviceInputWithDevice(device,error.ptr) ?: throw CaptureException(CaptureErrorCode.Device,error.value?.localizedDescription?:"Capture input unavailable")
    }
    private fun addAudio() {
        val device=AVCaptureDevice.defaultDeviceWithMediaType(AVMediaTypeAudio) ?: throw CaptureException(CaptureErrorCode.Unsupported,"Microphone device unavailable")
        val input=deviceInput(device);val output=AVCaptureAudioDataOutput()
        val delegate=CaptureDelegate(true,++audioGeneration,::sampleCallback)
        audioDelegate=delegate;output.setSampleBufferDelegate(delegate,queue.native)
        if(!session.canAddInput(input)||!session.canAddOutput(output))throw CaptureException(CaptureErrorCode.Configuration,"Microphone cannot be attached")
        session.addInput(input);session.addOutput(output);audioInput=input;audioOutput=output
    }
    fun pause(paused:Boolean) {
        if(closing||finishing)return
        clock.pause(paused);segmentReady=false;releasePending()
        if(paused) {
            audioOutput?.setSampleBufferDelegate(null,null);videoOutput?.setSampleBufferDelegate(null,null)
            session.stopRunning();retireVideoDelegate()
            session.beginConfiguration()
            try {
                audioOutput?.setSampleBufferDelegate(null,null)
                audioOutput?.let(session::removeOutput);audioInput?.let(session::removeInput)
                audioOutput=null;audioInput=null;retireAudioDelegate()
            }finally{session.commitConfiguration()}
            resumePausedPreview()
        }else{
            session.beginConfiguration();try{addAudio();videoOutput?.let(::attachVideoDelegate)}finally{session.commitConfiguration()}
            session.startRunning()
        }
    }
    fun prepareResume() {
        if(closing||finishing)return
        videoOutput?.setSampleBufferDelegate(null,null)
        session.stopRunning();retireVideoDelegate()
    }
    fun resumePausedPreview() {
        if(closing||finishing||!clock.paused)return
        videoOutput?.let { output -> attachVideoDelegate(output);session.startRunning() }
    }
    private fun sample(sample:CMSampleBufferRef,audio:Boolean) {
        if(!CMSampleBufferDataIsReady(sample)||CMSampleBufferGetNumSamples(sample)<=0)return
        if(!audio&&kind!=CaptureKind.VOICE)onFrame(captureFrame(sample,++serial,resource))
        if(kind==null||clock.paused||!acceptsSamples())return
        if(!segmentReady) {
            if(audio){if(firstAudio==null)firstAudio=OwnedSample(sample)}else{if(firstVideo==null)firstVideo=OwnedSample(sample)}
            if(firstAudio==null||kind!=CaptureKind.VOICE&&firstVideo==null)return
            val earliest=minOf(timestamp(checkNotNull(firstAudio).value),
                firstVideo?.let{timestamp(it.value)}?:Long.MAX_VALUE)
            clock.beginSegment(earliest)
            if(writer==null)startWriter()
            segmentReady=true
            val pendingAudio=firstAudio;val pendingVideo=firstVideo;firstAudio=null;firstVideo=null
            try {pendingAudio?.let{append(it.value,true)};pendingVideo?.let{append(it.value,false)}}finally{pendingAudio?.close();pendingVideo?.close()}
        }else append(sample,audio)
    }
    private fun startWriter()=memScoped {
        val first=checkNotNull(firstAudio)
        val audio=captureAudioFormat(first.value);audioFormat=audio
        val reserve=AppleCaptureOutput(checkNotNull(outputPath),if(kind==CaptureKind.VOICE)"m4a"else"mp4");output=reserve
        val error=alloc<ObjCObjectVar<NSError?>>();error.value=null
        val sink=AVAssetWriter(NSURL.fileURLWithPath(reserve.writerPath),checkNotNull(if(kind==CaptureKind.VOICE)AVFileTypeAppleM4A else AVFileTypeMPEG4),error.ptr)
        writer=sink
        val audioSettings=mapOf<Any?,Any?>(AVFormatIDKey to kAudioFormatMPEG4AAC,AVSampleRateKey to audio.rate,
            AVNumberOfChannelsKey to if(kind==CaptureKind.VOICE)1 else minOf(audio.channels,2),AVEncoderBitRateKey to if(kind==CaptureKind.VOICE)96000 else 128000)
        val microphone=AVAssetWriterInput(checkNotNull(AVMediaTypeAudio),audioSettings);microphone.expectsMediaDataInRealTime=true
        if(!sink.canAddInput(microphone))throw CaptureException(CaptureErrorCode.Configuration,"AAC recording input unavailable")
        sink.addInput(microphone);audioWriter=microphone
        firstVideo?.let{video->
            val image=CMSampleBufferGetImageBuffer(video.value) ?: throw CaptureException(CaptureErrorCode.Device,"Video format unavailable")
            val width=CVPixelBufferGetWidth(image).toInt();val height=CVPixelBufferGetHeight(image).toInt()
            require(width>0&&height>0&&width.toLong()*height<=MAX_CAPTURE_PIXELS)
            val settings=mapOf<Any?,Any?>(AVVideoCodecKey to AVVideoCodecTypeH264,AVVideoWidthKey to width,AVVideoHeightKey to height,
                AVVideoCompressionPropertiesKey to mapOf(AVVideoAverageBitRateKey to 4_000_000,AVVideoExpectedSourceFrameRateKey to 30))
            val camera=AVAssetWriterInput(checkNotNull(AVMediaTypeVideo),settings);camera.expectsMediaDataInRealTime=true
            if(!sink.canAddInput(camera))throw CaptureException(CaptureErrorCode.Configuration,"H264 recording input unavailable")
            sink.addInput(camera);videoWriter=camera
        }
        val started=sink.startWriting()
        reserve.writerStarted(required=started)
        if(!started)throw CaptureException(CaptureErrorCode.Device,sink.error?.localizedDescription?:error.value?.localizedDescription?:"Recording writer failed")
        sink.startSessionAtSourceTime(kCMTimeZero.readValue())
    }
    private fun append(sample:CMSampleBufferRef,audio:Boolean) {
        val sink=checkNotNull(writer);val input=checkNotNull(if(audio)audioWriter else videoWriter)
        if(!input.readyForMoreMediaData) {
            if(audio)throw CaptureException(CaptureErrorCode.Device,"Audio encoder backpressure exceeded the realtime capture budget")
            return // Real-time video is latest-frame; audio timestamps retain the shared timeline.
        }
        val source=timestamp(sample);val time=clock.timestamp(source) ?: return
        val format=if(audio)captureAudioFormat(sample)else null
        if(audio&&audioFormat?.let{it.rate!=format?.rate||it.channels!=format?.channels}==true)throw CaptureException(CaptureErrorCode.Interrupted,"Microphone format changed while recording")
        val shifted=retime(sample)
        try {if(!input.appendSampleBuffer(shifted))throw CaptureException(CaptureErrorCode.Device,sink.error?.localizedDescription?:"Recording sample was rejected")}
        finally{CFRelease(shifted)}
        val rawDuration=duration(sample,format)
        val nativeDuration=CMSampleBufferGetDuration(sample)
        val hostDuration=if(CMTimeGetSeconds(nativeDuration).isFinite()&&CMTimeGetSeconds(nativeDuration)>=0) {
            val begin=CMSampleBufferGetPresentationTimeStamp(sample)
            nanoseconds(CMTimeSubtract(hostTime(CMTimeAdd(begin,nativeDuration)),hostTime(begin)))
        }else rawDuration
        clock.accepted(time,hostDuration)
        if(audio){lastPeak=capturePeak(sample,checkNotNull(format));waveform.add(time,lastPeak)}
        onProgress(ClipProgress(durationMs=clock.durationNanos/1_000_000,positionMs=clock.durationNanos/1_000_000,peak=lastPeak))
    }
    private fun retime(sample:CMSampleBufferRef):CMSampleBufferRef=memScoped {
        val count=alloc<CMItemCountVar>();count.value=0
        var status=CMSampleBufferGetSampleTimingInfoArray(sample,0,null,count.ptr)
        if(status!=0)throw CaptureFailure("read recording sample timing",status)
        require(count.value in 1..4096)
        val entries=allocArray<CMSampleTimingInfo>(count.value.toInt())
        status=CMSampleBufferGetSampleTimingInfoArray(sample,count.value,entries,count.ptr)
        if(status!=0)throw CaptureFailure("copy recording sample timing",status)
        val shift=CMTimeMake(checkNotNull(clock.originNanos)+clock.removedNanos,1_000_000_000)
        for(index in 0 until count.value.toInt()) {
            val entry=entries[index]
            // Embedded C structs are borrowed views, not assignable CValue properties.
            // Snapshot every original field before placing transformed values into this array.
            val original=entry.presentationTimeStamp.readValue()
            val originalDuration=entry.duration.readValue()
            val originalDecode=entry.decodeTimeStamp.readValue()
            val converted=hostTime(original)
            if(CMTimeGetSeconds(originalDuration).isFinite()&&CMTimeGetSeconds(originalDuration)>=0)
                CMTimeSubtract(hostTime(CMTimeAdd(original,originalDuration)),converted).place(entry.duration.ptr)
            CMTimeSubtract(converted,shift).place(entry.presentationTimeStamp.ptr)
            if(CMTimeGetSeconds(originalDecode).isFinite())
                CMTimeSubtract(hostTime(originalDecode),shift).place(entry.decodeTimeStamp.ptr)
        }
        val out=alloc<CMSampleBufferRefVar>();out.value=null
        status=CMSampleBufferCreateCopyWithNewTiming(kCFAllocatorDefault,sample,count.value,entries,out.ptr)
        if(status!=0)throw CaptureFailure("retime recording sample",status)
        checkNotNull(out.value)
    }
    fun finish() {
        check(!closing&&!finishing)
        finishing=true;stopDevices();releasePending()
        val sink=writer ?: throw CaptureException(CaptureErrorCode.Inactive,"Recording has no media samples")
        audioWriter?.markAsFinished();videoWriter?.markAsFinished()
        writerFinishIssued=true
        sink.finishWritingWithCompletionHandler {
            queue.post {
                if(closing){finishClose();return@post}
                if(sink.status!=AVAssetWriterStatusCompleted){onFinished(Result.failure(CaptureException(CaptureErrorCode.Device,sink.error?.localizedDescription?:"Recording finalization failed")));return@post}
                val asset=AVURLAsset(NSURL.fileURLWithPath(checkNotNull(output).writerPath),null);finishingAsset=asset
                asset.loadValuesAsynchronouslyForKeys(listOf("duration")) {
                    queue.post {
                        if(closing)return@post
                        try {
                            val seconds=CMTimeGetSeconds(asset.duration)
                            if(!seconds.isFinite()||seconds<=0)throw CaptureException(CaptureErrorCode.Device,"Final recording duration unavailable")
                            if(isCancelled())throw kotlinx.coroutines.CancellationException("Capture cancelled before publication")
                            checkNotNull(output).publish();committed=true
                            onFinished(Result.success(RecordedClip(checkNotNull(resultPath),if(kind==CaptureKind.VOICE)"audio/mp4"else"video/mp4",(seconds*1000).roundToLong(),waveform.snapshot())))
                        }catch(error:Throwable){onFinished(Result.failure(error))}
                    }
                }
            }
        }
    }
    private fun releasePending(){firstAudio?.close();firstVideo?.close();firstAudio=null;firstVideo=null}
    private fun stopDevices() {
        audioOutput?.setSampleBufferDelegate(null,null);videoOutput?.setSampleBufferDelegate(null,null)
        session.stopRunning()
        session.beginConfiguration()
        try {session.outputs.filterIsInstance<AVCaptureOutput>().forEach(session::removeOutput);session.inputs.filterIsInstance<AVCaptureInput>().forEach(session::removeInput)}
        finally{session.commitConfiguration()}
        audioInput=null;audioOutput=null;videoOutput=null;retireAudioDelegate();retireVideoDelegate()
    }
    fun close():Deferred<Unit> {
        if(closing)return closeDone
        closing=true
        try {
            notifications.forEach{NSNotificationCenter.defaultCenter.removeObserver(it)};notifications.clear()
            stopDevices();releasePending();finishingAsset?.cancelLoading()
            val sink=writer
            if(!committed&&sink?.status==AVAssetWriterStatusWriting) {
                if(output?.ownsWriterPath()==true) {
                    // Apple's cancelWriting deletes its URL. Only permit that on our inode.
                    sink.cancelWriting();finishClose()
                }else {
                    // A replacement is foreign. Drain the already-open writer, never cancel
                    // against the replaced URL; no container is published from this path.
                    if(!writerFinishIssued) {
                        audioWriter?.markAsFinished();videoWriter?.markAsFinished();writerFinishIssued=true
                        sink.finishWritingWithCompletionHandler{queue.post{finishClose()}}
                    }
                    // An already-issued finish callback observes closing and completes cleanup.
                }
            }else finishClose()
        }catch(error:Throwable){finishClose(error)}
        return closeDone
    }
    private fun finishClose(error:Throwable?=null) {
        if(closeDone.isCompleted)return
        var failure=error
        try{output?.close()}catch(close:Throwable){if(failure==null)failure=close else if(failure!==close)failure!!.addSuppressed(close)}
        output=null;writer=null;audioWriter=null;videoWriter=null;finishingAsset=null
        failure?.let{closeDone.completeExceptionally(it)}?:closeDone.complete(Unit)
    }
}
