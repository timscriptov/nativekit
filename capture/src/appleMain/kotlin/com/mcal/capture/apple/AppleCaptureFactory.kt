@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class,kotlinx.coroutines.ExperimentalCoroutinesApi::class,kotlinx.coroutines.DelicateCoroutinesApi::class,com.mcal.io.NativeStorageHostApi::class)
package com.mcal.capture.apple

import com.mcal.capture.*
import com.mcal.io.nativeFilePath
import com.mcal.runtime.AsyncCloseable
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import platform.AVFoundation.*

@RequiresOptIn("NativeKit Apple window hosts own device/audio-session lifetimes; application capture uses CaptureProvider")
public annotation class AppleCaptureHostApi

/** A host-owned, input-capable audio-session borrow. Capture never changes shared AVAudioSession
 * policy. An inactive lease is terminal; reacquisition returns a new lease. False terminates this recording without automatically reopening devices. Close releases
 * only this borrow and must join any activation/interruption work it owns.
 */
@AppleCaptureHostApi
public interface AppleCaptureAudioLease:AsyncCloseable {
    public val active:StateFlow<Boolean>
    /** Revocation must await this backend stop before changing shared audio-session policy. */
    public fun installInputShutdown(stopInput:suspend()->Unit):AutoCloseable
}
@OptIn(AppleCaptureHostApi::class)
internal fun captureInputShutdown(lease:AppleCaptureAudioLease,stop:suspend()->Unit):AutoCloseable =
    lease.installInputShutdown { withContext(NonCancellable) { stop() } }

/** AVFoundation device owner for iOS/simulator and macOS. No active audio policy is retained by
 * prepareCapture. Each returned recording owns acquisition and joined release of its audio lease.
 */
@AppleCaptureHostApi
public class AppleCaptureFactory(
    parent:CoroutineScope,
    private val acquireAudio:suspend()->AppleCaptureAudioLease,
    private val changed:(layout:Boolean)->Unit={},
):CaptureFactory,AsyncCloseable {
    private val scope=CoroutineScope(parent.coroutineContext+SupervisorJob(parent.coroutineContext[Job]))
    private val lock=SynchronizedObject()
    private val resources=LinkedHashSet<AppleCapture>()
    private val permissions=LinkedHashSet<Deferred<Unit>>()
    private val closed=atomic(false)
    private val active=atomic(false)
    private val identity=ids.getAndIncrement()
    private var next=0L
    init{requireNotNull(parent.coroutineContext[Job]){"Capture needs an owning Job"}}
    override val captureCapabilities:CaptureCapabilities get(){
        val camera=AVCaptureDevice.devicesWithMediaType(AVMediaTypeVideo).filterIsInstance<AVCaptureDevice>()
        val audio=AVCaptureDevice.defaultDeviceWithMediaType(AVMediaTypeAudio)!=null
        return CaptureCapabilities(photo=camera.isNotEmpty(),audio=audio,video=camera.isNotEmpty()&&audio,pause=audio,
            videoPause=camera.isNotEmpty()&&audio,flip=camera.size>1)
    }
    private fun alive(){
        if(closed.value||!scope.isActive)throw CaptureException(CaptureErrorCode.Inactive,"Capture window is closed")
        if(!active.value)throw CaptureException(CaptureErrorCode.Inactive,"Capture window is not active")
    }
    override suspend fun prepareCapture(camera:Boolean,audio:Boolean,rearCamera:Boolean){
        alive()
        val caps=captureCapabilities
        if(camera&&!caps.photo||audio&&!caps.audio)throw CaptureException(CaptureErrorCode.Unsupported,"Capture device is unavailable on this host")
        val task=scope.async(start=CoroutineStart.LAZY){
            alive()
            if(camera)capturePermission(AVMediaTypeVideo,"NSCameraUsageDescription")
            if(audio)capturePermission(AVMediaTypeAudio,"NSMicrophoneUsageDescription")
            alive()
        }
        synchronized(lock){if(permissions.size>=16){task.cancel();throw CaptureException(CaptureErrorCode.Configuration,"Too many pending capture permission requests")};permissions.add(task)}
        try{task.start();task.await();currentCoroutineContext().ensureActive();alive()}
        finally{withContext(NonCancellable){task.cancelAndJoin()};synchronized(lock){permissions.remove(task)}}
    }
    override fun recordingExtension(kind:CaptureKind):String=if(kind==CaptureKind.VOICE)"m4a"else"mp4"
    override fun camera(rear:Boolean):CameraPreview{alive();requireCapturePermission(AVMediaTypeVideo,"NSCameraUsageDescription");return create(null,rear,null,null)}
    override fun record(output:CaptureOutput,request:CaptureRequest):CaptureRecording{
        alive();requireCapturePermission(AVMediaTypeAudio,"NSMicrophoneUsageDescription")
        if(request.kind!=CaptureKind.VOICE)requireCapturePermission(AVMediaTypeVideo,"NSCameraUsageDescription")
        return create(request.kind,request.rearCamera,output.fileSystem.nativeFilePath(output.path),output.path)
    }
    private fun create(kind:CaptureKind?,rear:Boolean,path:String?,resultPath:String?):AppleCapture{
        val resource="nativekit:apple-capture/$identity/${++next}"
        val capture=synchronized(lock){
            alive();if(resources.size>=4)throw CaptureException(CaptureErrorCode.Configuration,"Too many capture resources")
            AppleCapture(scope,acquireAudio,kind,rear,resource,path,resultPath,changed){released->synchronized(lock){resources.remove(released)}}.also{resources.add(it)}
        }
        capture.start();return capture
    }
    override suspend fun jpeg(frame:VideoFrame):ByteArray {alive();return withContext(Dispatchers.Default){currentCoroutineContext().ensureActive();captureJpeg(frame)}}
    override fun frame(resource:String):VideoFrame?=synchronized(lock){resources.firstNotNullOfOrNull{it.frame.value?.takeIf{frame->frame.resource==resource}}}
    public fun setActive(value:Boolean){
        if(closed.value)return
        active.value=value
        if(!value){synchronized(lock){permissions.toList()}.forEach{it.cancel()};synchronized(lock){resources.toList()}.forEach{it.cancel()}}
    }
    public fun dispose(){
        if(!closed.compareAndSet(false,true))return
        active.value=false;synchronized(lock){permissions.toList()}.forEach{it.cancel()};synchronized(lock){resources.toList()}.forEach{it.cancel()};scope.cancel()
    }
    override suspend fun closeAndJoin(){withContext(NonCancellable){
        dispose()
        val current=synchronized(lock){resources.toList()};var failure:Throwable?=null
        current.forEach{try{it.closeAndJoin()}catch(error:Throwable){if(failure==null)failure=error else if(failure!==error)failure!!.addSuppressed(error)}}
        scope.coroutineContext[Job]?.join();failure?.let{throw it}
    }}
    private companion object {val ids=atomic(1L)}
}

@OptIn(AppleCaptureHostApi::class)
internal class AppleCapture(
    owner:CoroutineScope,
    private val acquireAudio:suspend()->AppleCaptureAudioLease,
    private val kind:CaptureKind?,private val rear:Boolean,private val resource:String,
    private val outputPath:String?,private val resultPath:String?,private val changed:(Boolean)->Unit,
    private val released:(AppleCapture)->Unit,
):CameraPreview,CaptureRecording {
    private val scope=CoroutineScope(owner.coroutineContext+SupervisorJob(owner.coroutineContext[Job]))
    private val ownerContext=owner.coroutineContext.minusKey(Job)
    private val cancelled=atomic(false)
    private val wantedPaused=atomic(false)
    private val actualPaused=atomic(false)
    private val finishRequested=atomic(false)
    private var nativeFinishStarted=false
    private val acquisition=atomic<Deferred<AppleCaptureAudioLease>?>(null)
    private val gate=Mutex()
    private val queue=AppleCaptureQueue()
    private var backend:AppleCaptureBackend?=null
    private var lease:AppleCaptureAudioLease?=null
    private var shutdownRegistration:AutoCloseable?=null
    private var leaseWatcher:Job?=null
    private var transition:Job?=null
    private var worker:Job?=null
    private var mediaWatchdog:Job?=null
    private val ready=CompletableDeferred<Unit>()
    private val stopped=CompletableDeferred<Unit>()
    private val result=CompletableDeferred<RecordedClip>()
    private val hasMedia=atomic(false)
    private val mutableFrame=MutableStateFlow<VideoFrame?>(null)
    override val frame:StateFlow<VideoFrame?> = mutableFrame.asStateFlow()
    private val mutableError=MutableStateFlow<String?>(null)
    override val error:StateFlow<String?> = mutableError.asStateFlow()
    private val mutableProgress=MutableStateFlow(ClipProgress())
    override val progress:StateFlow<ClipProgress> = mutableProgress.asStateFlow()
    fun start(){
        check(worker==null)
        worker=scope.launch(start=CoroutineStart.ATOMIC){
            try {
                ensureActive()
                if(kind!=null)lease=acquireLease()
                watchLease()
                val paused=wantedPaused.value
                if(paused)releaseLease()
                queue.call {
                    backend=AppleCaptureBackend(queue,kind,rear,resource,outputPath,resultPath,
                        acceptsSamples={!cancelled.value&&!finishRequested.value&&!wantedPaused.value&&!actualPaused.value},isCancelled={cancelled.value},
                        onFrame={frame->if(!cancelled.value){if(kind==null)hasMedia.value=true;mutableFrame.value=frame}},
                        onProgress={value->if(!cancelled.value){hasMedia.value=true;mutableProgress.value=value}},onError=::fail,
                        onFinished={value->value.fold({clip->mutableProgress.value=mutableProgress.value.copy(finished=true);result.complete(clip);cancel()},::fail)})
                }
                lease?.let(::installShutdown)
                queue.call {
                    if(lease?.active?.value == false)throw CaptureException(CaptureErrorCode.Interrupted,"Borrowed microphone session is inactive")
                    checkNotNull(backend).start(audio=kind!=null&&lease!=null,paused=paused)
                }
                actualPaused.value=paused;watchLease();ready.complete(Unit)
                watchMedia()
                awaitCancellation()
            }catch(error:CancellationException){throw error}
            catch(error:Throwable){fail(error)}
            finally{withContext(NonCancellable){
                cancelled.value=true;acquisition.getAndSet(null)?.cancel();scope.cancel()
                transition?.cancelAndJoin();leaseWatcher?.cancelAndJoin();mediaWatchdog?.cancelAndJoin()
                var failure:Throwable?=null
                try{val nativeClose=queue.call{backend?.close()};nativeClose?.await();queue.call{backend=null};queue.call{Unit}}catch(error:Throwable){failure=error}
                try{releaseLease()}catch(error:Throwable){if(failure==null)failure=error else if(failure!==error)failure!!.addSuppressed(error)}
                mutableFrame.value=null
                if(!ready.isCompleted)ready.completeExceptionally(CancellationException("Capture closed"))
                if(!result.isCompleted)result.completeExceptionally(failure?:CancellationException("Capture closed before finalization"))
                try{withContext(ownerContext){released(this@AppleCapture);changed(true)}}catch(error:Throwable){if(failure==null)failure=error else if(failure!==error)failure!!.addSuppressed(error)}
                failure?.let{stopped.completeExceptionally(it)}?:stopped.complete(Unit)
            }}
        }
        scope.launch {
            var previous:VideoFrame?=null
            try{frame.collect{value->val old=previous;previous=value;changed(old==null||value==null||old.width!=value.width||old.height!=value.height)}}
            catch(error:CancellationException){throw error}catch(error:Throwable){fail(error)}
        }
        scope.launch{try{progress.collect{changed(false)}}catch(error:CancellationException){throw error}catch(error:Throwable){fail(error)}}
    }
    private suspend fun acquireLease():AppleCaptureAudioLease? {
        if(wantedPaused.value)return null
        val acquired=atomic<AppleCaptureAudioLease?>(null)
        val task=scope.async(start=CoroutineStart.LAZY){acquireAudio().also{acquired.value=it}}
        acquisition.value=task
        try {
            task.start();val value=task.await();currentCoroutineContext().ensureActive()
            if(wantedPaused.value)return null
            if(!value.active.value)throw CaptureException(CaptureErrorCode.Interrupted,"Borrowed microphone session is inactive")
            // Install ownership before the NonCancellable finally returns to a cancelled caller.
            // Its resume check can throw before a caller-side assignment executes.
            lease=value;acquired.value=null;return value
        }catch(error:CancellationException){if(scope.isActive&&wantedPaused.value)return null;throw error}
        finally{withContext(NonCancellable){task.cancelAndJoin();acquisition.compareAndSet(task,null);acquired.getAndSet(null)?.closeAndJoin()}}
    }
    private fun watchMedia(){
        mediaWatchdog?.cancel()
        mediaWatchdog=scope.launch{delay(10_000);if(!hasMedia.value&&!wantedPaused.value)fail(CaptureException(CaptureErrorCode.Device,"Capture produced no media samples"))}
    }
    private fun watchLease(){
        leaseWatcher?.cancel()
        val current=lease?:return
        leaseWatcher=scope.launch{current.active.first{!it};if(lease===current)fail(CaptureException(CaptureErrorCode.Interrupted,"Borrowed audio session was interrupted"))}
    }
    private fun installShutdown(value:AppleCaptureAudioLease) {
        check(shutdownRegistration==null)
        shutdownRegistration=captureInputShutdown(value) {
            // Revocation owns policy deactivation; only stop and join the native backend here.
            queue.call{backend?.close()}?.await()
        }
    }
    private suspend fun releaseLease(){
        leaseWatcher?.cancelAndJoin();leaseWatcher=null
        val registration=shutdownRegistration;shutdownRegistration=null
        val old=lease;lease=null
        var failure:Throwable?=null
        try{registration?.close()}catch(error:Throwable){failure=error}
        try{old?.closeAndJoin()}catch(error:Throwable){if(failure==null)failure=error else if(failure!==error)failure!!.addSuppressed(error)}
        failure?.let{throw it}
    }
    fun cancel(){if(cancelled.compareAndSet(false,true)){mutableFrame.value=null;acquisition.value?.cancel();scope.cancel()}}
    private fun fail(error:Throwable){
        if(cancelled.value)return
        val message=error.message?:"Capture failed"
        mutableError.value=message;mutableProgress.value=mutableProgress.value.copy(error=message)
        if(!ready.isCompleted)ready.completeExceptionally(error)
        result.completeExceptionally(error);cancel()
    }
    override fun pause(paused:Boolean){
        check(kind!=null&&!cancelled.value&&!finishRequested.value){"Recording is closed or finalizing"}
        wantedPaused.value=paused
        if(paused){acquisition.value?.cancel();mediaWatchdog?.cancel()}
        if(transition?.isActive==true)return
        transition=scope.launch {
            try {
                ready.await()
                gate.withLock{
                    while(actualPaused.value!=wantedPaused.value&&!cancelled.value){
                        if(wantedPaused.value){queue.call{backend?.pause(true)};actualPaused.value=true;releaseLease()}
                        else{
                            queue.call{backend?.prepareResume()}
                            lease=acquireLease()
                            if(wantedPaused.value){releaseLease();queue.call{backend?.resumePausedPreview()};continue}
                            lease?.let(::installShutdown)
                            queue.call{
                                if(lease?.active?.value != true)throw CaptureException(CaptureErrorCode.Interrupted,"Borrowed microphone session is inactive")
                                backend?.pause(false)
                            };actualPaused.value=false;watchLease();hasMedia.value=false;watchMedia()
                        }
                    }
                }
            }catch(error:CancellationException){throw error}catch(error:Throwable){fail(error)}
        }
    }
    override suspend fun finish():RecordedClip {
        check(kind!=null)
        try {
            if(result.isCompleted){val clip=result.await();withContext(NonCancellable){stopped.await()};return clip}
            finishRequested.value=true;acquisition.value?.cancel()
            ready.await();transition?.join()
            gate.withLock {
                if(!nativeFinishStarted){check(!cancelled.value);queue.call{checkNotNull(backend).finish()};nativeFinishStarted=true;withContext(NonCancellable){releaseLease()}}
            }
            val clip=result.await();withContext(NonCancellable){stopped.await()};return clip
        }catch(error:Throwable){result.completeExceptionally(error);withContext(NonCancellable){cancel();stopped.await()};throw error}
    }
    override suspend fun closeAndJoin(){withContext(NonCancellable){cancel();stopped.await()}}
}
