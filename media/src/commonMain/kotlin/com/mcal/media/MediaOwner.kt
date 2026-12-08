package com.mcal.media

import com.mcal.audio.AudioOwner
import com.mcal.lifecycle.Lifecycle
import com.mcal.lifecycle.LifecycleState
import com.mcal.runtime.AsyncCloseable
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

@RequiresOptIn("NativeKit window hosts create MediaOwner; application code inherits window.media.")
public annotation class MediaHostApi
public data class MediaOwnerOptions(public val maximumRuntimes: Int = 8) {
    init { require(maximumRuntimes in 1..64) }
}
private class MediaOwnerCall(val owner: MediaOwner, val parent: MediaOwnerCall?) : AbstractCoroutineContextElement(Key) {
    val active = atomic(true)
    companion object Key : CoroutineContext.Key<MediaOwnerCall>
}

/** Lazily owns Media runtimes, including pending driver creation and source operations.
 * Destruction/parent cancellation cancels them immediately and closeAndJoin awaits disposal.
 * Backgrounding does not destroy playback. The OS may still suspend an audio output.
 */
@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
public class MediaOwner internal constructor(
    parent: CoroutineScope, private val lifecycle: Lifecycle, private val options: MediaOwnerOptions,
    prepare: () -> Unit, audio: () -> AudioOwner?,
    private val createRuntime: suspend (MediaRuntimeOptions, MediaOwner, Job) -> MediaRuntime,
) : AbstractCoroutineContextElement(Key), AsyncCloseable {
    public companion object Key : CoroutineContext.Key<MediaOwner>
    @MediaHostApi public constructor(parent: CoroutineScope, lifecycle: Lifecycle,
        options: MediaOwnerOptions = MediaOwnerOptions(), prepareRuntime: () -> Unit = {},
        audio: () -> AudioOwner? = { parent.coroutineContext[AudioOwner] }) :
        this(parent,lifecycle,options,prepareRuntime,audio,{ request,owner,job -> openPlatformMediaRuntime(request,owner,job) })

    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(checkNotNull(parent.coroutineContext[Job])) + this)
    private val lock = SynchronizedObject()
    private var prepareRuntime: (() -> Unit)? = prepare
    private var audioProvider: (() -> AudioOwner?)? = audio
    private val children = mutableListOf<AsyncCloseable>()
    private val leases = mutableMapOf<MediaRuntime,MediaLease>()
    private var count = 0
    private var completion: CompletableDeferred<Unit>? = null
    private val watcher = atomic<Job?>(null)
    public val runtimeCount: Int get() = synchronized(lock) { count }
    private val observation = lifecycle.observe { state ->
        if (state == LifecycleState.Destroyed) { scope.cancel(); watcher.value?.cancel() }
    }
    init {
        val observer = parent.launch(start = CoroutineStart.ATOMIC) {
            try { lifecycle.state.first { it == LifecycleState.Destroyed } }
            finally { closeAndJoin() }
        }
        watcher.value = observer
        if (!scope.isActive) observer.cancel()
    }
    private fun alive() {
        if (completion != null || !scope.isActive || lifecycle.state.value == LifecycleState.Destroyed) throw mediaClosed()
    }
    /** Host teardown preflight. Run before cancelling an outer owner that also owns Media. */
    @MediaHostApi public suspend fun checkCloseAllowed() { checkReentry() }
    internal suspend fun checkReentry() {
        var creation = currentCoroutineContext()[MediaOwnerCall]
        while (creation != null) {
            if (creation.owner === this && creation.active.value) throw MediaException(MediaFailure.Busy,"Media creation cannot re-enter its owner")
            creation = creation.parent
        }
        var call = currentCoroutineContext()[MediaCall]
        while (call != null) {
            if (call.runtime.owner === this && call.active.value) throw MediaException(MediaFailure.Busy,"Media source callbacks cannot re-enter their owner or its runtimes")
            call = call.parent
        }
    }
    internal fun inheritedAudio(): AudioOwner? = synchronized(lock) { audioProvider }?.invoke()
    internal fun retire(runtime: MediaRuntime) = synchronized(lock) {
        children.removeAll { it === runtime }; leases.remove(runtime)?.release()
    }
    private fun retire(pending: Pending) { synchronized(lock) { children.removeAll { it === pending } } }

    public suspend fun open(options: MediaRuntimeOptions = MediaRuntimeOptions()): MediaRuntime {
        checkReentry()
        val parentCreation = currentCoroutineContext()[MediaOwnerCall]
        val parentMedia = currentCoroutineContext()[MediaCall]
        val pending = synchronized(lock) {
            alive()
            if (count >= this.options.maximumRuntimes) throw MediaException(MediaFailure.Limit,"Media owner runtime limit reached")
            count++
            val lease = MediaLease { synchronized(lock) { count-- } }
            val result = atomic<MediaRuntime?>(null)
            val task = scope.async(context = parentMedia ?: EmptyCoroutineContext, start = CoroutineStart.LAZY) {
                val call = MediaOwnerCall(this@MediaOwner,parentCreation)
                withContext(call) {
                    try {
                        val prepare = synchronized(lock) { alive(); checkNotNull(prepareRuntime) }
                        prepare(); currentCoroutineContext().ensureActive()
                        val runtime = createRuntime(options,this@MediaOwner,checkNotNull(scope.coroutineContext[Job]))
                        result.value = runtime
                        synchronized(lock) {
                            alive(); check(runtime.owner === this@MediaOwner) { "Media factory returned an unowned runtime" }
                            leases[runtime] = lease; children += runtime
                        }
                        runtime
                    } finally { call.active.value = false }
                }
            }
            Pending(task,result,lease).also { children += it }
        }
        try {
            pending.task.start(); val result = pending.task.await()
            currentCoroutineContext().ensureActive(); synchronized(lock) { alive() }
            pending.result.value = null; return result
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                try { pending.closeAndJoin() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
            }
            if (error is CancellationException) { currentCoroutineContext().ensureActive(); if (!scope.isActive) throw mediaClosed() }
            throw error
        } finally { retire(pending) }
    }
    private class Pending(val task: Deferred<MediaRuntime>, val result: kotlinx.atomicfu.AtomicRef<MediaRuntime?>,
        private val lease: MediaLease) : AsyncCloseable {
        override suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
            try { task.cancel(); task.join(); result.getAndSet(null)?.closeAndJoin(); Unit }
            finally { lease.release() }
        }
    }
    override suspend fun closeAndJoin() {
        checkReentry()
        val caller = currentCoroutineContext()[Job]
        withContext(NonCancellable) {
            var first = false
            val done = synchronized(lock) { completion ?: CompletableDeferred<Unit>().also { completion = it; first = true } }
            if (first) {
                var failure: Throwable? = null
                suspend fun release(block: suspend () -> Unit) {
                    try { block() } catch (error: Throwable) { if (failure == null) failure = error else if (failure !== error) failure?.addSuppressed(error) }
                }
                observation.close(); scope.cancel(); watcher.value?.cancel()
                for (resource in synchronized(lock) { children.asReversed().toList() }) release { resource.closeAndJoin() }
                release { scope.coroutineContext[Job]?.join() }
                synchronized(lock) { children.clear(); leases.clear(); prepareRuntime = null; audioProvider = null }
                failure?.let { done.completeExceptionally(it) } ?: done.complete(Unit)
            }
            try { done.await() } finally { watcher.value?.takeIf { it !== caller }?.join() }
        }
    }
}
