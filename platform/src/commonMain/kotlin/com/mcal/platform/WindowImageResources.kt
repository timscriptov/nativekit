@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.mcal.platform

import com.mcal.image.ui.ImageUiOwner
import com.mcal.lifecycle.*
import com.mcal.runtime.AsyncCloseable
import com.mcal.ui.renderer.UiPixels
import kotlinx.coroutines.*
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** Internal ownership boundary; tests can model delayed acquisition without an OS decoder. */
internal interface WindowImageBinding:AsyncCloseable {
    val context:CoroutineContext
    fun resolve(source:String):UiPixels?
}
private class RealWindowImageBinding(private val owner:ImageUiOwner):WindowImageBinding {
    override val context:CoroutineContext get()=owner
    override fun resolve(source:String):UiPixels?=owner.resolve(source)
    override suspend fun closeAndJoin(){owner.closeAndJoin()}
}

/** Keeps the image backend alive through scene finalization even when onDestroy must immediately
 * cancel the application's device/JNI scope. All mutation belongs to the same host UI dispatcher.
 * This owns a staging job, not a second cache; only the real owner resolves pixels.
 */
internal class WindowImageResources(
    parent:CoroutineScope,windowLifecycle:Lifecycle,private val identity:ApplicationIdentity,
    private val imageContext:CoroutineContext=EmptyCoroutineContext,
    private val acquire:suspend(CoroutineScope,Lifecycle,ApplicationIdentity)->WindowImageBinding={scope,life,id->
        RealWindowImageBinding(ImageUiOwner.open(scope,life,id.applicationId,id.assetNamespace))
    },
):AsyncCloseable {
    private val imageLifecycle=Lifecycle(windowLifecycle.state.value.also{
        require(parent.coroutineContext[Job]!=null&&parent.coroutineContext[ContinuationInterceptor] is CoroutineDispatcher)
        require(imageContext[Job]==null&&imageContext[ContinuationInterceptor]==null){"Image configuration must not replace the host Job or UI dispatcher"}
        check(it!=LifecycleState.Destroyed)
    })
    private val job=SupervisorJob()
    private val scope=CoroutineScope(parent.coroutineContext.minusKey(Job)+imageContext+job)
    private var binding:WindowImageBinding?=null
    private var opening:Deferred<Unit>?=null
    private var started=false
    private var stopped=false
    private var closing:CompletableDeferred<Unit>?=null
    private var cleanupFailure:Throwable?=null
    private val observation=windowLifecycle.observe { value ->
        // Terminal backend teardown is deferred until the host has joined its scene/effects.
        if(!stopped)imageLifecycle.moveTo(if(value==LifecycleState.Destroyed)LifecycleState.Created else value)
    }
    val context:CoroutineContext get(){check(!stopped);return checkNotNull(binding){"Window images are not initialized"}.context+imageContext}
    fun resolve(source:String):UiPixels?=if(stopped)null else binding?.resolve(source)
    suspend fun open() {
        currentCoroutineContext().ensureActive()
        check(!started&&!stopped);started=true
        val task=scope.async(start=CoroutineStart.ATOMIC) {
            var created:WindowImageBinding?=null
            try {
                ensureActive()
                // Own the result before returning from an uncancellable acquisition barrier.
                // A cancelled dispatcher handoff must not drop a newly created backend.
                withContext(NonCancellable){created=acquire(scope,imageLifecycle,identity)}
                ensureActive();check(!stopped)
                binding=created;created=null
            }finally{withContext(NonCancellable){try{created?.closeAndJoin()}catch(error:Throwable){cleanupFailure=error;throw error}}}
        };opening=task
        try{task.await();currentCoroutineContext().ensureActive();check(!stopped)}
        catch(error:Throwable){withContext(NonCancellable){try{closeAndJoin()}catch(close:Throwable){if(close!==error)error.addSuppressed(close)}};throw error}
    }
    /** Immediately stops presentation/decodes but leaves idle backend ownership for scene cleanup. */
    fun stop(){if(stopped)return;stopped=true;observation.close();imageLifecycle.moveTo(LifecycleState.Created);opening?.takeIf{!it.isCompleted}?.cancel()}
    override suspend fun closeAndJoin(){withContext(NonCancellable){
        closing?.let{it.await();return@withContext}
        val done=CompletableDeferred<Unit>();closing=done;stop()
        try{
            job.cancelAndJoin();val owner=binding;binding=null;var failure=cleanupFailure
            try{owner?.closeAndJoin()}catch(error:Throwable){if(failure==null)failure=error else if(failure!==error)failure!!.addSuppressed(error)}
            imageLifecycle.moveTo(LifecycleState.Destroyed)
            if(failure==null)done.complete(Unit)else done.completeExceptionally(failure!!)
        }catch(error:Throwable){done.completeExceptionally(error)}
        done.await()
    }}
}
