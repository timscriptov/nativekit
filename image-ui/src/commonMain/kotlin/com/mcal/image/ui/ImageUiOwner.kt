@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.mcal.image.ui

import com.mcal.assets.*
import com.mcal.image.*
import com.mcal.lifecycle.*
import com.mcal.runtime.AsyncCloseable
import com.mcal.ui.renderer.UiPixels
import com.mcal.ui.widget.UiImage
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext

/** One SDK window's image resources. Host lifecycle, composition, resolve and dispose calls belong
 * to the parent's UI dispatcher. Namespace/cache inputs identify app AND account; recreate on logout.
 * Install this context element in UiCompositionOwner and chain resolve into the SDK canvas resolver.
 */
public class ImageUiOwner internal constructor(
    parent:CoroutineScope,private val lifecycle:Lifecycle,private val backend:ImageUiBackend,
    private val limits:ImageLimits,private val maximumImages:Int,private val clock:ImageUiClock,
):AbstractCoroutineContextElement(Key),AsyncCloseable {
    public companion object Key:CoroutineContext.Key<ImageUiOwner> {
        public suspend fun open(
            parent:CoroutineScope,lifecycle:Lifecycle,applicationId:String,namespace:String,
            assetLimits:AssetLimits=AssetLimits(),
            imageLimits:ImageLimits=ImageLimits(maxDecodeBytes=32L*1024*1024,maxDimension=1024),
            maximumReservedBytes:Long=512L*1024*1024,maximumImages:Int=8,
        ):ImageUiOwner {
            require(parent.coroutineContext[Job]!=null){"An owning UI scope is required"}
            val ui=parent.coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher ?: throw IllegalArgumentException("An owning UI dispatcher is required")
            require(maximumImages in 1..128 && assetLimits.maximumAssetBytes<=imageLimits.maxEncodedBytes)
            require(maximumReservedBytes>=imageLimits.maxDecodeBytes*2+assetLimits.maximumAssetBytes.toLong()*2)
            currentCoroutineContext().ensureActive()
            var acquired:ImageUiOwner?=null
            try {
                val result=withContext(NonCancellable+ui) {
                    check(parent.isActive&&lifecycle.state.value!=LifecycleState.Destroyed){"Image owner is inactive"}
                    val assets=AssetLoader.open(parent,applicationId,namespace,assetLimits)
                    var pool:ImagePool?=null
                    try {
                        check(parent.isActive&&lifecycle.state.value!=LifecycleState.Destroyed)
                        val created=ImagePool(parent,maximumReservedBytes,maximumImages);pool=created
                        ImageUiOwner(parent,lifecycle,PoolImageUiBackend(assets,created,imageLimits),imageLimits,maximumImages,DefaultImageUiClock()).also{acquired=it}
                    }catch(error:Throwable){
                        try{pool?.closeAndJoin()}catch(close:Throwable){if(close!==error)error.addSuppressed(close)}
                        try{assets.closeAndJoin()}catch(close:Throwable){if(close!==error)error.addSuppressed(close)}
                        throw error
                    }
                }
                currentCoroutineContext().ensureActive()
                check(parent.isActive&&lifecycle.state.value!=LifecycleState.Destroyed){"Image owner is inactive"}
                return result
            }catch(error:Throwable){
                withContext(NonCancellable){try{acquired?.closeAndJoin()}catch(close:Throwable){if(close!==error)error.addSuppressed(close)}}
                throw error
            }
        }
        private val identities=atomic(0L)
    }
    private val dispatcher=checkNotNull(parent.coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher)
    private val identity=identities.incrementAndGet().also{check(it>0)}
    private val job=SupervisorJob(parent.coroutineContext[Job])
    private val scope=CoroutineScope(parent.coroutineContext+job+this)
    private class Entry(val resource:String,val epoch:Long) {var pixels:UiPixels?=null;var task:Job?=null}
    private val entries=linkedMapOf<String,Entry>()
    private var serial=0L
    private var frameSerial=0L
    private var epoch=0L
    private var closed=false
    private var cleanupFailure:Throwable?=null
    private val cleanup=CompletableDeferred<Unit>()
    private var observation:LifecycleObservation?=null
    init {
        require(parent.coroutineContext[Job]!=null && maximumImages in 1..128)
        observation=lifecycle.observe { state ->
            if(!state.isAtLeast(LifecycleState.Started)) {
                check(epoch<Long.MAX_VALUE);epoch++
                entries.values.toList().forEach{it.pixels=null;it.task?.cancel()}
            }
            if(state==LifecycleState.Destroyed)dispose()
        }
        if(closed){observation?.close();observation=null}
    }
    /** Opaque resources only; unknown/retired/closed resources resolve to null. No GPU cache here. */
    public fun resolve(resource:String):UiPixels? = if(closed||!job.isActive||resource.length>128||!resource.startsWith("@nativekit-image-ui/"))null else entries[resource]?.pixels
    /** Immediately gates publication, detaches lifecycle callbacks and cancels all requests. UI only. */
    public fun dispose() {
        if(closed)return
        closed=true;observation?.close();observation=null
        entries.values.forEach{it.pixels=null};job.cancel()
    }
    // A real child finalizer also owns cleanup when the parent window Job is cancelled before
    // a factory result is delivered. ATOMIC ensures queued cancellation still runs the finalizer.
    private val lifetime=scope.launch(start=CoroutineStart.ATOMIC) {
        val self=coroutineContext[Job]
        try{awaitCancellation()}finally{withContext(NonCancellable){
            dispose()
            job.children.filter{it!==self}.toList().forEach{it.join()}
            entries.clear();var failure=cleanupFailure
            try{backend.closeAndJoin()}catch(error:Throwable){if(failure==null)failure=error else if(failure!==error)failure!!.addSuppressed(error)}
            if(failure==null)cleanup.complete(Unit)else cleanup.completeExceptionally(failure!!)
        }}
    }
    override suspend fun closeAndJoin() { withContext(NonCancellable+dispatcher) {
        dispose();job.join();cleanup.await()
    } }
    private fun current(entry:Entry):Boolean = !closed && job.isActive && lifecycle.state.value.isAtLeast(LifecycleState.Started) && epoch==entry.epoch && entries[entry.resource]===entry
    private fun publish(entry:Entry,info:ImageInfo,frame:DecodedUiFrame,size:Long) {
        val rgba=frame.consume();require(rgba.size.toLong()==size)
        check(frameSerial<Long.MAX_VALUE)
        entry.pixels=UiPixels(info.width,info.height,rgba,++frameSerial,entry.resource)
    }
    /** Restart only while started, after the previous presentation has joined its cleanup. */
    internal suspend fun presentWhileStarted(source:AssetSource,policy:AssetPolicy,animate:Boolean,playback:ImagePlayback,onUpdate:(ImageUiUpdate)->Unit) {
        lifecycle.repeatOn(LifecycleState.Started) {
            while (isActive) {
                val attemptEpoch = epoch
                try {
                    present(source,policy,animate,playback,onUpdate)
                    // A terminal load failure is displayed until a lifecycle restart.
                    awaitCancellation()
                } catch (cancelled:CancellationException) {
                    currentCoroutineContext().ensureActive()
                    if (closed || !job.isActive) return@repeatOn
                    if (epoch == attemptEpoch) throw cancelled
                    // The owner synchronously cancels entries on every stop. StateFlow can
                    // conflate a rapid stop/resume, so also restart after that child cancellation.
                    val state=lifecycle.state.first { it==LifecycleState.Destroyed || it.isAtLeast(LifecycleState.Started) }
                    if(state==LifecycleState.Destroyed)return@repeatOn
                }
            }
        }
    }
    internal suspend fun present(source:AssetSource,policy:AssetPolicy,animate:Boolean,playback:ImagePlayback,onUpdate:(ImageUiUpdate)->Unit) {
        check(currentCoroutineContext()[ContinuationInterceptor]===dispatcher){"Image UI effects must use their owner's UI dispatcher"}
        if(closed||!job.isActive||!lifecycle.state.value.isAtLeast(LifecycleState.Started))throw CancellationException("Image owner is inactive")
        if(entries.size>=maximumImages||cleanupFailure!=null){onUpdate(ImageUiUpdate.Failed(AsyncImageFailure.CapacityOrDecode));return}
        check(serial<Long.MAX_VALUE)
        val entry=Entry("@nativekit-image-ui/$identity/${++serial}",epoch);entries[entry.resource]=entry
        val task=scope.async(start=CoroutineStart.ATOMIC) {
            var lease:ImageUiLease?=null
            try {
                ensureActive();if(!current(entry))throw CancellationException("Image request is no longer current")
                onUpdate(ImageUiUpdate.Loading)
                ensureActive();if(!current(entry))throw CancellationException("Image request is no longer current")
                lease=backend.open(source,policy);ensureActive()
                val info=lease.info;val size=info.width.toLong()*info.height*4
                require(info.width in 1..limits.maxDimension&&info.height in 1..limits.maxDimension&&size in 1..Int.MAX_VALUE.toLong()&&size*8<=limits.maxDecodeBytes)
                val image=UiImage(entry.resource,info.width,info.height)
                var passes=1;var frame=lease.next() ?: throw ImageException("Image has no frames")
                var deadline=clock.now()
                while(true) {
                    ensureActive();if(!current(entry))throw CancellationException("Image request is no longer current")
                    require(frame.durationMillis in 0..limits.maxFrameDurationMillis)
                    publish(entry,info,frame,size)
                    onUpdate(ImageUiUpdate.Ready(image))
                    if(!animate||!info.animated)break
                    val delay=maxOf(16,frame.durationMillis).toLong()*1_000_000
                    if(deadline>Long.MAX_VALUE-delay)throw ImageException("Animation clock exhausted")
                    deadline=maxOf(deadline,clock.now())
                    if(deadline>Long.MAX_VALUE-delay)throw ImageException("Animation clock exhausted")
                    deadline+=delay
                    var now=clock.now()
                    while(now<deadline){ensureActive();if(!current(entry))throw CancellationException("Image request is no longer current");val next=clock.frame();require(next>=now){"Animation clock moved backwards"};now=next}
                    deadline=maxOf(deadline,now) // Decode latency never creates an unbounded catch-up burst.
                    ensureActive();if(!current(entry))throw CancellationException("Image request is no longer current")
                    val next=lease.next()
                    if(next!=null){frame=next;continue}
                    val repeat=when(playback){ImagePlayback.Once->false;is ImagePlayback.Repeat->passes<playback.count;ImagePlayback.Forever->true}
                    if(!repeat)break
                    lease.reset();ensureActive();if(passes<Int.MAX_VALUE)passes++
                    frame=lease.next() ?: throw ImageException("Reset image has no frames")
                }
                // Keep its reservation while the renderer can resolve the displayed final frame.
                awaitCancellation()
            }catch(error:CancellationException){throw error}
            catch(error:Throwable){
                entry.pixels=null
                if(current(entry))onUpdate(ImageUiUpdate.Failed(when(error){is ImageResetUnsupportedException->AsyncImageFailure.ResetUnsupported;is AssetUnavailableException->AsyncImageFailure.Unavailable;else->AsyncImageFailure.CapacityOrDecode}))
            }finally{withContext(NonCancellable){
                entry.pixels=null
                try{lease?.closeAndJoin()}catch(error:Throwable){
                    val previous=cleanupFailure;if(previous==null)cleanupFailure=error else if(previous!==error)previous.addSuppressed(error)
                    throw error
                }finally{if(entries[entry.resource]===entry)entries.remove(entry.resource)}
            }}
        }
        entry.task=task
        try{task.await()}finally{withContext(NonCancellable){task.cancelAndJoin()}}
    }
}
