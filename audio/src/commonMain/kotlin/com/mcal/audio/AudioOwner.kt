package com.mcal.audio

import com.mcal.lifecycle.Lifecycle
import com.mcal.lifecycle.LifecycleState
import com.mcal.runtime.AsyncCloseable
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.asStateFlow
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

@RequiresOptIn("NativeKit window hosts create audio owners; application code uses window.audio.")
public annotation class AudioHostApi

/** Window-owned audio. Backgrounding closes inputs; destruction closes every owned runtime.
 * Output streams may continue while the window is stopped, subject to OS background policy.
 */
@OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class, AudioHostApi::class)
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
    internal val retainedRuntimeCount:Int get()=registry.count
    internal var runtimeFactory: suspend (AudioRuntimeOptions) -> AudioRuntime = ::openPlatformAudio
    private val retirementFailure = atomic<Throwable?>(null)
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
    private fun active(value:Boolean){
        val plan=synchronized(gate){
            if(completion.value!=null)return@synchronized null
            if(value){if(epoch==null)epoch=InputEpoch(scope,previous,requestInputPermission);null}
            else retireEpoch()
        }
        retire(plan)
    }
    /** Snapshot under gate; flow revocation, callbacks and async teardown always start after it unlocks. */
    private fun retireEpoch():Pair<InputEpoch,Deferred<Unit>?>? {
        val old=epoch?:return null;epoch=null
        retiring.removeAll{it.isCompleted}
        if(!old.hasWork)return old to null
        val closing=CoroutineScope(scope.coroutineContext.minusKey(Job)).async(start=CoroutineStart.LAZY){
            withContext(NonCancellable){try{old.closeAndJoin()}catch(error:Throwable){retirementFailure.compareAndSet(null,error);throw error}}
        }
        retiring+=closing;previous=closing
        return old to closing
    }
    private fun retire(plan:Pair<InputEpoch,Deferred<Unit>?>?){plan?:return;plan.first.cancel();plan.second?.start()}
    public suspend fun open(options: AudioRuntimeOptions = AudioRuntimeOptions()): AudioRuntime = openOwned(registry, scope) {
        alive()
        prepareRuntime()
        currentCoroutineContext().ensureActive()
        val raw = runtimeFactory(options)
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
    /** Holds SDK microphone/session policy without opening a PCM stream. The window epoch owns it. */
    @AudioHostApi
    public suspend fun acquireInputSession(): AudioInputLease {
        checkOwnerInputShutdown()
        val selected = synchronized(gate) {
            alive()
            if(!lifecycle.state.value.isAtLeast(LifecycleState.Started))throw AudioException(AudioFailure.Interrupted,"Microphone owner is not visible")
            epoch ?: InputEpoch(scope,previous,requestInputPermission).also{epoch=it}
        }
        return selected.policy {
            val runtime=open(AudioRuntimeOptions(maximumStreams=1,maximumBufferBytes=65536,maximumDevices=1))
            try {
                val session=runtime.session ?: throw AudioException(AudioFailure.Unsupported,"This runtime has no SDK audio session")
                val lease=session.acquireInputLease()
                RuntimeInputLease(lease,runtime)
            } catch(error:Throwable){withContext(NonCancellable){try{runtime.closeAndJoin()}catch(close:Throwable){if(error!==close)error.addSuppressed(close)}};throw error}
        }
    }
    override suspend fun closeAndJoin() {
        checkOwnerInputShutdown()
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
                val retired=synchronized(gate) { retireEpoch() };retire(retired)
                scope.cancel(); watcher.value?.cancel()
                release { registry.closeAndJoin() }
                for (retired in synchronized(gate) { retiring.toList() }) release { retired.await() }
                retirementFailure.value?.let { error -> release { throw error } }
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
                fresh.complete(Unit)
            }
            catch (error: Throwable) { fresh.completeExceptionally(error); throw error }
            finally { owner.registry.retire(this@OwnedRuntime) }
        }
    }
}

private class InputEpoch(parent: CoroutineScope, predecessor: Deferred<Unit>?, private val permission: suspend () -> Unit) : AsyncCloseable {
    private val registry = AudioResources()
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val predecessor=atomic(predecessor)
    private val policyCount=atomic(0)
    val hasWork:Boolean get()=registry.hasResources || scope.coroutineContext[Job]?.children?.any()==true
    fun cancel() { registry.retirePolicies();scope.cancel() }
    private suspend fun awaitPrevious(){val previous=predecessor.value;try{previous?.await()}finally{predecessor.compareAndSet(previous,null)}}
    suspend fun policy(block:suspend()->AudioInputLease):AudioInputLease {
        while(true){val count=policyCount.value;if(count>=64)throw AudioException(AudioFailure.Limit,"Window input leases exceed their 64-owner budget");if(policyCount.compareAndSet(count,count+1))break}
        var transferred=false
        try{return openOwned(registry,scope){
            awaitPrevious();currentCoroutineContext().ensureActive();permission();currentCoroutineContext().ensureActive()
            val raw=block();var wrapped:OwnedPolicy?=null
            try{
                currentCoroutineContext().ensureActive()
                if(!raw.active.value)throw AudioException(AudioFailure.Interrupted,"Input session was retired before acquisition completed")
                wrapped=OwnedPolicy(raw,registry,scope){policyCount.decrementAndGet()}
                transferred=true;registry.add(wrapped);wrapped.start();currentCoroutineContext().ensureActive();wrapped
            }catch(error:Throwable){withContext(NonCancellable){try{wrapped?.closeAndJoin()?:raw.closeAndJoin()}catch(close:Throwable){if(error!==close)error.addSuppressed(close)}};throw error}
        }}finally{if(!transferred)policyCount.decrementAndGet()}
    }
    suspend fun open(block: suspend () -> AudioInput): AudioInput = openOwned(registry, scope) {
        awaitPrevious(); currentCoroutineContext().ensureActive()
        permission(); currentCoroutineContext().ensureActive()
        val raw = block()
        val wrapped = OwnedInput(raw, registry, scope)
        try { registry.add(wrapped); wrapped.start(); wrapped }
        catch (error: Throwable) { withContext(NonCancellable) { wrapped.closeAndJoin() }; throw error }
    }
    override suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
        this@InputEpoch.cancel()
        try { registry.closeAndJoin() } finally {
            try{scope.coroutineContext[Job]?.join()}finally{awaitPrevious()}
        }
    }
    private class OwnedPolicy(raw:AudioInputLease,private val registry:AudioResources,scope:CoroutineScope,private val releaseSlot:()->Unit):AudioInputLease,RevocableInput,InputLeaseIdentity {
        override val shutdownIdentity=(raw as? InputLeaseIdentity)?.shutdownIdentity?:Any()
        private val resource=atomic<AudioInputLease?>(raw)
        private val mutableActive=kotlinx.coroutines.flow.MutableStateFlow(raw.active.value)
        override val active:kotlinx.coroutines.flow.StateFlow<Boolean> = mutableActive.asStateFlow()
        private val completion=atomic<CompletableDeferred<Unit>?>(null)
        private val observer=scope.launch(start=CoroutineStart.LAZY){raw.active.first{!it};closeAndJoin()}
        fun start(){observer.start()}
        override fun retire(){mutableActive.value=false}
        @OptIn(AudioHostApi::class)
        override fun installInputShutdown(stopInput:suspend()->Unit):AutoCloseable {
            if(!active.value)throw closed()
            return (resource.value?:throw closed()).installInputShutdown(stopInput)
        }
        override suspend fun closeAndJoin(){
            checkInputShutdownReentry(shutdownIdentity)
            val caller=currentCoroutineContext()[Job]
            withContext(NonCancellable){
                val fresh=CompletableDeferred<Unit>()
                if(completion.compareAndSet(null,fresh)){
                    retire()
                    var failure:Throwable?=null
                    try{resource.getAndSet(null)?.closeAndJoin()}
                    catch(error:Throwable){failure=error}
                    finally{observer.cancel();if(observer!==caller)observer.join();registry.retire(this@OwnedPolicy);releaseSlot()}
                    failure?.let{fresh.completeExceptionally(it)}?:fresh.complete(Unit)
                }else if(observer===caller)return@withContext
                checkNotNull(completion.value).await();if(observer!==caller)observer.join()
            }
        }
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
    val count:Int get()=synchronized(lock){resources.size}
    val hasResources:Boolean get()=synchronized(lock){resources.isNotEmpty()}
    fun retirePolicies(){val policies=synchronized(lock){resources.filterIsInstance<RevocableInput>()};policies.forEach{it.retire()}}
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

private interface RevocableInput { fun retire() }
/** Retains no runtime/session reference once closed, even if an application retains the token. */
private class RuntimeInputLease(raw:AudioInputLease,runtime:AudioRuntime):AudioInputLease,InputLeaseIdentity {
    override val shutdownIdentity=(raw as? InputLeaseIdentity)?.shutdownIdentity?:Any()
    private val resources=atomic<Pair<AudioInputLease,AudioRuntime>?>(raw to runtime)
    override val active=raw.active
    private val completion=atomic<CompletableDeferred<Unit>?>(null)
    @OptIn(AudioHostApi::class)
    override fun installInputShutdown(stopInput:suspend()->Unit):AutoCloseable {
        if(!active.value)throw closed()
        return (resources.value?.first?:throw closed()).installInputShutdown(stopInput)
    }
    override suspend fun closeAndJoin(){
        checkInputShutdownReentry(shutdownIdentity)
        withContext(NonCancellable){
        val fresh=CompletableDeferred<Unit>()
        if(completion.compareAndSet(null,fresh)){
            val owned=resources.getAndSet(null)
            try{try{owned?.first?.closeAndJoin()}finally{owned?.second?.closeAndJoin()};fresh.complete(Unit)}
            catch(error:Throwable){fresh.completeExceptionally(error)}
        }
        checkNotNull(completion.value).await()
        }
    }
}

private suspend fun checkOwnerInputShutdown(){
    if(currentCoroutineContext()[InputShutdownCall]!=null)
        throw AudioException(AudioFailure.InvalidInput,"An input shutdown callback cannot acquire or close its audio owner")
}
