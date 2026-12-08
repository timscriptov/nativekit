package com.mcal.audio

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

@RequiresOptIn("NativeKit window hosts create audio owners; application code uses window.audio.")
public annotation class AudioHostApi

/** Window-owned audio. Backgrounding closes inputs; destruction closes every owned runtime.
 * Output streams may continue while the window is stopped, subject to OS background policy.
 */
@OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)
public class AudioOwner @AudioHostApi constructor(
    parent: CoroutineScope,
    private val lifecycle: Lifecycle,
    private val prepareRuntime: () -> Unit = {},
    private val requestInputPermission: suspend () -> Unit = {},
    private val beforeClose: suspend () -> Unit,
    private val checkCanClose: suspend () -> Unit,
) : AbstractCoroutineContextElement(Key), AsyncCloseable {
    public companion object Key : CoroutineContext.Key<AudioOwner>
    /** Retains the permission callback as the last argument for existing host call sites. */
    @AudioHostApi public constructor(parent: CoroutineScope, lifecycle: Lifecycle,
        prepareRuntime: () -> Unit = {}, requestInputPermission: suspend () -> Unit = {}) :
        this(parent,lifecycle,prepareRuntime,requestInputPermission,{},{})
    private val registry = AudioResources()
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(checkNotNull(parent.coroutineContext[Job])) + this)
    private val gate = SynchronizedObject()
    private var epoch: InputEpoch? = null
    private var previous: Deferred<Unit>? = null
    private val retiring = mutableListOf<Deferred<Unit>>()
    private val completion = atomic<CompletableDeferred<Unit>?>(null)
    private val watcher = atomic<Job?>(null)
    private val observation = lifecycle.observe { state ->
        active(state.isAtLeast(LifecycleState.Started))
        if (state == LifecycleState.Destroyed) { scope.cancel(); watcher.value?.cancel() }
    }
    init {
        val observer = parent.launch(start = CoroutineStart.ATOMIC) {
            try {
                lifecycle.state.first { it == LifecycleState.Destroyed }
            } finally { closeAndJoin() }
        }
        watcher.value = observer
        if (completion.value != null) observer.cancel()
    }
    private fun alive() {
        if (completion.value != null || !scope.isActive || lifecycle.state.value == LifecycleState.Destroyed) throw closed()
    }
    private fun active(value: Boolean) = synchronized(gate) {
        if (completion.value != null) return@synchronized
        if (value) {
            if (epoch == null) epoch = InputEpoch(scope, previous, requestInputPermission)
        } else retireEpoch()
    }
    /** Caller holds gate. Teardown runs independently of a cancelled window job and is joined below. */
    private fun retireEpoch() {
        val old = epoch ?: return
        epoch = null; old.cancel()
        retiring.removeAll { it.isCompleted && !it.isCancelled }
        val closing = CoroutineScope(scope.coroutineContext.minusKey(Job)).async(start = CoroutineStart.ATOMIC) {
            withContext(NonCancellable) { old.closeAndJoin() }
        }
        retiring += closing; previous = closing
    }
    public suspend fun open(options: AudioRuntimeOptions = AudioRuntimeOptions()): AudioRuntime = openOwned(registry, scope) {
        alive()
        prepareRuntime()
        currentCoroutineContext().ensureActive()
        val raw = openPlatformAudio(options)
        val wrapped = OwnedRuntime(raw, this@AudioOwner)
        try { registry.add(wrapped); wrapped }
        catch (error: Throwable) { withContext(NonCancellable) { wrapped.closeAndJoin() }; throw error }
    }
    private suspend fun input(block: suspend () -> AudioInput): AudioInput {
        val selected = synchronized(gate) {
            alive()
            // Read host state directly as well: Flow delivery may lag an onStop event.
            if (!lifecycle.state.value.isAtLeast(LifecycleState.Started)) throw AudioException(AudioFailure.Interrupted, "Microphone owner is not visible")
            epoch ?: InputEpoch(scope, previous, requestInputPermission).also { epoch = it }
        }
        return selected.open(block)
    }
    override suspend fun closeAndJoin() {
        checkCanClose()
        val caller = currentCoroutineContext()[Job]
        withContext(NonCancellable) {
            val fresh = CompletableDeferred<Unit>()
            if (completion.compareAndSet(null, fresh)) {
                var failure: Throwable? = null
                suspend fun release(block: suspend () -> Unit) {
                    try { block() } catch (error: Throwable) {
                        if (failure == null) failure = error else if (failure !== error) failure?.addSuppressed(error)
                    }
                }
                release { beforeClose() }
                observation.close()
                synchronized(gate) { retireEpoch() }
                scope.cancel(); watcher.value?.cancel()
                release { registry.closeAndJoin() }
                for (retired in synchronized(gate) { retiring.toList() }) release { retired.await() }
                release { scope.coroutineContext[Job]?.join() }
                synchronized(gate) { retiring.clear(); previous = null }
                failure?.let { fresh.completeExceptionally(it) } ?: fresh.complete(Unit)
            }
            try { checkNotNull(completion.value).await() }
            finally { watcher.value?.takeIf { it !== caller }?.join() }
        }
    }
    private class OwnedRuntime(private val raw: AudioRuntime, private val owner: AudioOwner) : AudioRuntime by raw {
        private val completion = atomic<CompletableDeferred<Unit>?>(null)
        private val inputs = AudioResources()
        private val inputScope = CoroutineScope(owner.scope.coroutineContext + SupervisorJob(owner.scope.coroutineContext[Job]))
        override suspend fun openInput(options: AudioStreamOptions): AudioInput {
            if (completion.value != null) throw closed()
            return openOwned(inputs, inputScope) { owner.input { raw.openInput(options) } }
        }
        override suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
            val fresh = CompletableDeferred<Unit>()
            if (!completion.compareAndSet(null, fresh)) { checkNotNull(completion.value).await(); return@withContext }
            try {
                inputScope.cancel()
                try { inputs.closeAndJoin() } finally { raw.closeAndJoin(); inputScope.coroutineContext[Job]?.join() }
                owner.registry.retire(this@OwnedRuntime); fresh.complete(Unit)
            }
            catch (error: Throwable) { fresh.completeExceptionally(error); throw error }
        }
    }
}

private class InputEpoch(parent: CoroutineScope, private val predecessor: Deferred<Unit>?, private val permission: suspend () -> Unit) : AsyncCloseable {
    private val registry = AudioResources()
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    fun cancel() { scope.cancel() }
    suspend fun open(block: suspend () -> AudioInput): AudioInput = openOwned(registry, scope) {
        predecessor?.await(); currentCoroutineContext().ensureActive()
        permission(); currentCoroutineContext().ensureActive()
        val raw = block()
        val wrapped = OwnedInput(raw, registry, scope)
        try { registry.add(wrapped); wrapped.start(); wrapped }
        catch (error: Throwable) { withContext(NonCancellable) { wrapped.closeAndJoin() }; throw error }
    }
    override suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
        this@InputEpoch.cancel()
        try { registry.closeAndJoin() } finally { scope.coroutineContext[Job]?.join() }
    }
    private class OwnedInput(private val raw: AudioInput, private val registry: AudioResources, scope: CoroutineScope) : AudioInput by raw {
        private val completion = atomic<CompletableDeferred<Unit>?>(null)
        private val observer = scope.launch(start = CoroutineStart.LAZY) {
            raw.state.first { it is AudioStreamState.Closed || it is AudioStreamState.Failed }
            registry.retire(this@OwnedInput)
        }
        fun start() { observer.start() }
        override suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
            val fresh = CompletableDeferred<Unit>()
            if (!completion.compareAndSet(null, fresh)) { checkNotNull(completion.value).await(); return@withContext }
            try { raw.closeAndJoin(); observer.cancelAndJoin(); registry.retire(this@OwnedInput); fresh.complete(Unit) }
            catch (error: Throwable) { fresh.completeExceptionally(error); throw error }
        }
    }
}

/** Retiring resources do not accumulate in long-lived windows. Creation and close are atomic. */
private class AudioResources : AsyncCloseable {
    private val lock = SynchronizedObject()
    private val resources = mutableListOf<AsyncCloseable>()
    private var completion: CompletableDeferred<Unit>? = null
    fun add(resource: AsyncCloseable) = synchronized(lock) { if (completion != null) throw closed(); resources += resource }
    fun <T : AsyncCloseable> create(block: () -> T): T = synchronized(lock) {
        if (completion != null) throw closed()
        block().also { resources += it }
    }
    fun retire(resource: AsyncCloseable) { synchronized(lock) { resources.removeAll { it === resource } } }
    override suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
        var first = false
        val done = synchronized(lock) { completion ?: CompletableDeferred<Unit>().also { completion = it; first = true } }
        if (first) {
            var failure: Throwable? = null
            for (resource in synchronized(lock) { resources.asReversed().toList() }) {
                try { resource.closeAndJoin() } catch (error: Throwable) {
                    if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error)
                }
            }
            synchronized(lock) { resources.clear() }
            failure?.let { done.completeExceptionally(it) } ?: done.complete(Unit)
        }
        done.await()
    }
}
private class PendingOwned<T : AsyncCloseable>(val task: Deferred<T>, val result: kotlinx.atomicfu.AtomicRef<T?>) : AsyncCloseable {
    override suspend fun closeAndJoin(): Unit = withContext(NonCancellable) { task.cancel(); task.join(); result.getAndSet(null)?.closeAndJoin() }
}
private suspend fun <T : AsyncCloseable> openOwned(registry: AudioResources, scope: CoroutineScope, block: suspend () -> T): T {
    val pending = registry.create {
        val result = atomic<T?>(null)
        PendingOwned(scope.async(start = CoroutineStart.LAZY) { block().also { result.value = it } }, result)
    }
    try { pending.task.start(); return pending.task.await() }
    catch (error: Throwable) { withContext(NonCancellable) { pending.closeAndJoin() }; throw error }
    finally { registry.retire(pending) }
}
