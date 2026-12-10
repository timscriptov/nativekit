package com.mcal.audio

import com.mcal.runtime.AsyncCloseable
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

public enum class AudioSessionCategory { Automatic, Playback, PlayAndRecord }
public enum class AudioMicrophonePermission { Unknown, Granted, Denied }
public data class AudioSessionOptions(
    public val category: AudioSessionCategory = AudioSessionCategory.Automatic,
    public val mixWithOthers: Boolean = false,
    public val defaultToSpeaker: Boolean = false,
    public val allowBluetooth: Boolean = false,
)
public data class AudioSessionCapabilities(
    public val categories: Boolean,
    public val routeOptions: Boolean,
    public val microphonePermissionRequest: Boolean,
    public val interruptionNotifications: Boolean,
)
public sealed interface AudioSessionState {
    public data object Inactive : AudioSessionState
    public data object Active : AudioSessionState
    /** Streams are closed on interruption. Explicitly activate and reopen to recover. */
    public data class Interrupted(public val resumeAllowed: Boolean) : AudioSessionState
    public data class Failed(public val error: AudioException) : AudioSessionState
    public data object Closed : AudioSessionState
}
/** SDK-owned session. Deactivation closes its runtime's streams and pending opens;
 * activation permits new streams. Platform category/route controls are capability-gated.
 */
public interface AudioInputLease : AsyncCloseable {
    /** SDK input policy ownership, without opening a PCM stream. False is terminal for this lease. */
    public val active: StateFlow<Boolean>
    /** Register before device use. The callback stops/joins input and must not close this lease or its owner. */
    @AudioHostApi
    public fun installInputShutdown(stopInput: suspend () -> Unit): AutoCloseable =
        throw AudioException(AudioFailure.Unsupported,"This custom input lease has no SDK shutdown registration")
}

public interface AudioSession : AsyncCloseable {
    public val capabilities: AudioSessionCapabilities
    public val state: StateFlow<AudioSessionState>
    public val microphonePermission: StateFlow<AudioMicrophonePermission>
    public suspend fun configure(options: AudioSessionOptions)
    public suspend fun activate()
    public suspend fun deactivate()
    public suspend fun requestMicrophonePermission(): AudioMicrophonePermission
    public suspend fun acquireInputLease(): AudioInputLease = throw AudioException(AudioFailure.Unsupported,"This custom audio session does not provide SDK input leases")
}
internal interface InputLeaseIdentity { val shutdownIdentity: Any }
internal class InputShutdownCall(val lease:Any,val session:Any) : AbstractCoroutineContextElement(Key) {
    companion object Key:CoroutineContext.Key<InputShutdownCall>
}
internal suspend fun checkInputShutdownReentry(identity:Any) {
    if(currentCoroutineContext()[InputShutdownCall]?.lease===identity)
        throw AudioException(AudioFailure.InvalidInput,"An input shutdown callback cannot close its own audio lease")
}
internal interface AudioSessionDriver {
    val policyActive:Boolean
    val capabilities: AudioSessionCapabilities
    val microphonePermission: StateFlow<AudioMicrophonePermission>
    suspend fun configure(options: AudioSessionOptions, input: Boolean)
    suspend fun activate()
    suspend fun deactivate()
    suspend fun requestMicrophonePermission(): AudioMicrophonePermission
    suspend fun close()
}
internal open class DefaultAudioSessionDriver : AudioSessionDriver {
    private val activated=atomic(false)
    override val policyActive:Boolean get()=activated.value
    override val capabilities = AudioSessionCapabilities(false, false, false, false)
    override val microphonePermission: StateFlow<AudioMicrophonePermission> = MutableStateFlow(AudioMicrophonePermission.Unknown).asStateFlow()
    override suspend fun configure(options: AudioSessionOptions, input: Boolean) {
        if (options != AudioSessionOptions()) throw AudioException(AudioFailure.Unsupported, "This OS does not expose the requested audio session category or route controls")
    }
    override suspend fun activate() {activated.value=true}
    override suspend fun deactivate() {activated.value=false}
    override suspend fun requestMicrophonePermission(): AudioMicrophonePermission = throw AudioException(AudioFailure.Unsupported, "Microphone permission is controlled by this SDK host or OS")
    override suspend fun close() {activated.value=false}
}
internal class SdkAudioSession(
    parent: CoroutineScope,
    private val stopStreams: suspend () -> Unit,
    private val activateBeforeOpen: Boolean = true,
    createDriver: ((AudioSessionState) -> Unit) -> AudioSessionDriver,
) : AudioSession {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val completion = atomic<CompletableDeferred<Unit>?>(null)
    private val mutableState = MutableStateFlow<AudioSessionState>(AudioSessionState.Inactive)
    override val state: StateFlow<AudioSessionState> = mutableState.asStateFlow()
    private val gate = Mutex()
    private val lock = SynchronizedObject()
    private var options = AudioSessionOptions()
    private var epoch = InputRequests(scope)
    private var pending = 0
    private var transition: CompletableDeferred<Unit>? = null
    private val leases = LinkedHashSet<InputLease>()
    private val retiredLeases = LinkedHashSet<InputLease>()
    private val identity=Any()
    private val notificationEpoch = atomic(0L)
    private val interruptionDrain = atomic<Job?>(null)
    private val notificationLock = SynchronizedObject()
    private val retired = ArrayList<InputRequests>()
    private val driverInitialized = CompletableDeferred<Unit>()
    private val watcher = atomic<Job?>(null)
    private fun changed(value:AudioSessionState) {
        notificationEpoch.incrementAndGet()
        mutableState.update { if (it == AudioSessionState.Closed) it else value }
        if ((value is AudioSessionState.Interrupted || value is AudioSessionState.Failed) && mutableState.value != AudioSessionState.Closed) {
            var revoke:(()->Unit)?=null;var start:Job?=null
            synchronized(notificationLock) {
                if (interruptionDrain.value?.isCompleted != false) {
                    val claimed=synchronized(lock){claimRetirementLocked()}
                    revoke=claimed.revoke
                    val drain=scope.launch(start=CoroutineStart.LAZY){
                        try{driverInitialized.await();drainInputs(true,value,claimed)}
                        catch(cancel:CancellationException){throw cancel}
                        catch(error:Throwable){val failure=error as? AudioException?:AudioException(AudioFailure.Backend,"Interrupted audio teardown failed",error);mutableState.update{if(it==AudioSessionState.Closed)it else AudioSessionState.Failed(failure)}}
                    }
                    interruptionDrain.value=drain;start=drain
                }else revoke=synchronized(lock){retireInputsLocked()}
            }
            revoke?.invoke();start?.start()
        }
    }
    private val driver = createDriver(::changed)
    init {
        driverInitialized.complete(Unit)
        val observer = parent.launch(start = CoroutineStart.ATOMIC) {
            try { awaitCancellation() } finally { runCatching { closeAndJoin() } }
        }
        watcher.value = observer
        if (completion.value != null) observer.cancel()
    }
    override val capabilities: AudioSessionCapabilities get() = driver.capabilities
    override val microphonePermission: StateFlow<AudioMicrophonePermission> get() = driver.microphonePermission
    private fun alive() { if (completion.value != null || !scope.isActive || mutableState.value == AudioSessionState.Closed) throw closed() }
    private suspend fun <T> owned(block: suspend () -> T): T {
        val task = scope.async(start = CoroutineStart.UNDISPATCHED) { block() }
        try { return task.await() } finally { task.cancel(); withContext(NonCancellable) { task.join() } }
    }
    internal val retainedInputLeases:Int get()=synchronized(lock){leases.size}
    internal val pendingInputLeases:Int get()=synchronized(lock){pending}
    private fun hasInput(): Boolean = synchronized(lock) { leases.isNotEmpty() }
    private fun validate(next: AudioSessionOptions, input: Boolean) {
        if (input && next.category == AudioSessionCategory.Playback)
            throw AudioException(AudioFailure.DeviceBusy,"An explicit Playback session cannot own input")
    }
    private suspend fun checkSessionReentry(){if(currentCoroutineContext()[InputShutdownCall]?.session===identity)throw AudioException(AudioFailure.InvalidInput,"An input shutdown callback cannot reenter its audio session")}
    override suspend fun configure(options: AudioSessionOptions) { checkSessionReentry();owned { awaitTransition();gate.withLock {
        alive(); applyLocked(options,hasInput(),mutableState.value == AudioSessionState.Active)
    } } }
    private suspend fun awaitTransition(){while(true){val current=synchronized(lock){transition}?:return;current.await()}}
    private suspend fun awaitInterruption() {
        while (true) { val drain = interruptionDrain.value ?: return; drain.join(); if (interruptionDrain.value === drain) return }
    }
    override suspend fun activate() { checkSessionReentry();owned { awaitInterruption();awaitTransition(); gate.withLock { alive(); applyLocked(options,hasInput(),true) } } }
    /** Configure/activation is a transaction. A cancelled grant never leaves a phantom input policy. */
    private suspend fun applyLocked(next: AudioSessionOptions, nextInput: Boolean, activate: Boolean) {
        synchronized(lock) { if(transition!=null)throw AudioException(AudioFailure.Interrupted,"Audio input policy is retiring") }
        validate(next,nextInput)
        val old = options; val oldInput = hasInput(); val oldState = mutableState.value; val notification = notificationEpoch.value
        var configured = false
        try {
            driver.configure(next,nextInput); configured = true
            if (activate) driver.activate()
            currentCoroutineContext().ensureActive()
            if (notificationEpoch.value != notification && mutableState.value is AudioSessionState.Interrupted)
                throw AudioException(AudioFailure.Interrupted,"Audio session was interrupted during activation")
            alive(); options = next
            if (activate) mutableState.value = AudioSessionState.Active
        } catch (failure: Throwable) {
            if (configured) withContext(NonCancellable) {
                try {
                    if (completion.value == null && notificationEpoch.value == notification) {
                        driver.configure(old,oldInput)
                        if(oldState==AudioSessionState.Active){
                            if(driver.policyActive)mutableState.value=oldState
                            else changed(AudioSessionState.Interrupted(true))
                        }else{driver.deactivate();mutableState.value=oldState}
                    }
                }catch(rollback:Throwable){
                    if(failure!==rollback)failure.addSuppressed(rollback)
                    changed(AudioSessionState.Failed(failure as? AudioException?:AudioException(AudioFailure.Backend,"Audio policy activation failed",failure)))
                }
            }else if(oldState==AudioSessionState.Active&&!driver.policyActive){
                changed(AudioSessionState.Failed(failure as? AudioException?:AudioException(AudioFailure.Backend,"Audio policy configuration failed",failure)))
            }
            throw failure
        }
    }
    override suspend fun acquireInputLease(): AudioInputLease {checkSessionReentry();return acquirePolicy(activate = true)}
    private suspend fun acquirePolicy(activate: Boolean): AudioInputLease {
        val selected = reserveInput()
        val result = atomic<InputLease?>(null)
        val task = selected.scope.async(start = CoroutineStart.LAZY) {
            if (capabilities.microphonePermissionRequest && driver.requestMicrophonePermission() != AudioMicrophonePermission.Granted)
                throw AudioException(AudioFailure.PermissionDenied,"Microphone permission was denied")
            currentCoroutineContext().ensureActive(); awaitInterruption()
            gate.withLock {
                alive()
                synchronized(lock) { if (epoch !== selected || transition != null) throw AudioException(AudioFailure.Interrupted,"Input session epoch was retired") }
                val previous = mutableState.value
                val previousNotification=notificationEpoch.value
                applyLocked(options,true,activate)
                try {
                    currentCoroutineContext().ensureActive()
                    val lease = InputLease(this@SdkAudioSession).also { it.admit() }
                    synchronized(lock) {
                        alive(); if (epoch !== selected || transition != null) throw AudioException(AudioFailure.Interrupted,"Input session epoch was retired")
                        leases.add(lease)
                    }
                    result.value = lease; lease
                } catch (failure: Throwable) {
                    withContext(NonCancellable) {
                        if (completion.value == null && notificationEpoch.value==previousNotification) {
                            try { driver.configure(options,hasInput()); if (previous != AudioSessionState.Active) { driver.deactivate(); mutableState.value = previous } else if(!driver.policyActive)changed(AudioSessionState.Interrupted(true)) }
                            catch (rollback: Throwable) { if (failure !== rollback) failure.addSuppressed(rollback) }
                        }
                    }
                    throw failure
                }
            }
        }
        try { task.start(); val lease = task.await(); currentCoroutineContext().ensureActive(); result.value = null; return lease }
        catch (failure: Throwable) { withContext(NonCancellable) { task.cancel(); task.join(); result.getAndSet(null)?.closeAndJoin() }; throw failure }
        finally { synchronized(lock) { pending-- } }
    }
    private suspend fun reserveInput(): InputRequests {
        while (true) {
            currentCoroutineContext().ensureActive()
            val selected = synchronized(lock) {
                alive(); val barrier = transition
                if (barrier != null) null to barrier
                else {
                    if (leases.size + pending >= 64) throw AudioException(AudioFailure.Limit,"Audio input leases exceed their 64-owner budget")
                    pending++; epoch to null
                }
            }
            selected.first?.let { return it }
            checkNotNull(selected.second).await()
        }
    }
    /** Stream holders use the same policy token and release it only after native stream teardown. */
    internal suspend fun <T> openStream(input: Boolean, block: suspend (AudioInputLease?) -> T): T {
        if (input) {
            val lease = acquirePolicy(activateBeforeOpen)
            try { currentCoroutineContext().ensureActive(); return block(lease) }
            catch (failure: Throwable) { withContext(NonCancellable) { lease.closeAndJoin() }; throw failure }
        }
        awaitInterruption(); awaitTransition(); gate.withLock { alive(); applyLocked(options,hasInput(),activateBeforeOpen); if (!activateBeforeOpen) mutableState.value = AudioSessionState.Active }
        currentCoroutineContext().ensureActive(); return block(null)
    }
    internal suspend fun <T> open(input: Boolean, block: suspend () -> T): T = openStream(input) { block() }
    override suspend fun requestMicrophonePermission(): AudioMicrophonePermission {checkSessionReentry();return owned { alive(); driver.requestMicrophonePermission() }}
    private fun retireInputs(){val revoke=synchronized(lock){retireInputsLocked()};revoke()}
    /** Snapshot only: callers revoke flows/cancel jobs after releasing every synchronized lock. */
    private fun retireInputsLocked():()->Unit {
        val old=epoch;epoch=InputRequests(scope)
        retired.removeAll{it.scope.coroutineContext[Job]?.isCompleted==true}
        if(old !in retired)retired.add(old)
        val input=leases.toList();retiredLeases.addAll(input);leases.clear()
        return {
            input.forEach{it.retire()};old.scope.cancel()
            synchronized(lock){retired.removeAll{it.scope.coroutineContext[Job]?.isCompleted==true}}
        }
    }
    private class InputTransition(val barrier:CompletableDeferred<Unit>,val previous:CompletableDeferred<Unit>?,val revoke:()->Unit)
    private fun claimRetirementLocked():InputTransition {
        val barrier=CompletableDeferred<Unit>();val previous=transition;transition=barrier
        return InputTransition(barrier,previous,retireInputsLocked())
    }
    private suspend fun drainInputs(deactivate:Boolean,state:AudioSessionState,claimed:InputTransition?=null){
        val selected=claimed?:synchronized(lock){alive();claimRetirementLocked()}.also{it.revoke()}
        withContext(NonCancellable){
            var failure:Throwable?=null
            suspend fun dispose(block:suspend()->Unit){try{block()}catch(error:Throwable){if(failure==null)failure=error else if(failure!==error)failure?.addSuppressed(error)}}
            try{
                dispose{selected.previous?.await()}
                val old=synchronized(lock){retired.toList()}
                old.forEach{dispose{it.scope.coroutineContext[Job]?.join()}}
                // PCM/pending runtime opens are owned here. Retired policy tokens cannot reconfigure the driver.
                dispose{stopStreams()}
                val input=synchronized(lock){retiredLeases.toList()}
                input.forEach{dispose{it.stopInputAndJoin()}}
                dispose{gate.withLock{if(completion.value==null&&deactivate){driver.deactivate();driver.configure(options,false);mutableState.value=state}}}
                synchronized(lock){retired.removeAll{it in old};retiredLeases.removeAll{it in input}}
                failure?.let{error->mutableState.update{if(it==AudioSessionState.Closed)it else AudioSessionState.Failed(error as? AudioException?:AudioException(AudioFailure.Backend,"Audio input shutdown failed",error))};throw error}
            }finally{synchronized(lock){if(transition===selected.barrier)transition=null};selected.barrier.complete(Unit)}
        }
    }
    override suspend fun deactivate(){checkSessionReentry();owned{drainInputs(true,AudioSessionState.Inactive)}}
    private suspend fun release(lease: InputLease) {
        lease.retire()
        val removed = synchronized(lock) { leases.remove(lease) }
        if (!removed || completion.value != null) return
        var failed: Throwable? = null
        gate.withLock {
            if (completion.value == null) {
                try { applyLocked(options,hasInput(),mutableState.value == AudioSessionState.Active) }
                catch (failure: Throwable) { failed = failure }
            }
        }
        failed?.let { failure ->
            // Other owners may still be using input. Stop/join them before releasing OS policy.
            changed(AudioSessionState.Failed(failure as? AudioException ?: AudioException(AudioFailure.Backend,"Input policy release failed",failure)))
            throw failure
        }
    }
    override suspend fun closeAndJoin() {
        checkSessionReentry()
        val caller = currentCoroutineContext()[Job]
        withContext(NonCancellable) {
            val fresh = CompletableDeferred<Unit>()
            if (completion.compareAndSet(null,fresh)) {
                mutableState.value = AudioSessionState.Closed
                retireInputs(); scope.cancel()
                var failure: Throwable? = null
                suspend fun dispose(block: suspend () -> Unit) { try { block() } catch (error: Throwable) { if (failure == null) failure = error else if (failure !== error) failure?.addSuppressed(error) } }
                dispose { scope.coroutineContext[Job]?.join() }
                dispose { stopStreams() }
                synchronized(lock){retiredLeases.toList()}.forEach{lease->dispose{lease.stopInputAndJoin()}}
                dispose { gate.withLock { driver.close() } }
                synchronized(lock) { retired.clear(); retiredLeases.clear(); transition?.complete(Unit); transition = null }
                failure?.let { fresh.completeExceptionally(it) } ?: fresh.complete(Unit)
            }
            try { checkNotNull(completion.value).await() }
            finally { watcher.value?.takeIf { it !== caller }?.let { it.cancel(); it.join() } }
        }
    }
    private class InputRequests(parent: CoroutineScope) { val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job])) }
    private suspend fun awaitShutdownGate(){gate.withLock{}}
    private class InputLease(owner: SdkAudioSession) : AudioInputLease,InputLeaseIdentity {
        private val owner=atomic<SdkAudioSession?>(owner)
        private val sessionIdentity=owner.identity
        override val shutdownIdentity=Any()
        private val mutableActive = MutableStateFlow(false)
        override val active: StateFlow<Boolean> = mutableActive.asStateFlow()
        private val completion = atomic<CompletableDeferred<Unit>?>(null)
        private val shutdown = atomic<CompletableDeferred<Unit>?>(null)
        private val hookLock=SynchronizedObject()
        private var admitted=false
        private var shutdownGate:(suspend()->Unit)?={owner.awaitShutdownGate()}
        private class Hook(val id:Any,val stop:suspend()->Unit)
        private var hook:Hook?=null
        fun admit(){synchronized(hookLock){admitted=true};mutableActive.value=true}
        fun retire(){synchronized(hookLock){admitted=false;owner.value=null};mutableActive.value=false}
        @OptIn(AudioHostApi::class)
        override fun installInputShutdown(stopInput:suspend()->Unit):AutoCloseable {
            val id=Any()
            synchronized(hookLock){
                if(!admitted||shutdown.value!=null)throw closed()
                if(hook!=null)throw AudioException(AudioFailure.Limit,"An input lease supports one shutdown registration")
                hook=Hook(id,stopInput)
            }
            return AutoCloseable{synchronized(hookLock){if(hook?.id===id)hook=null}}
        }
        suspend fun stopInputAndJoin(){
            checkInputShutdownReentry(shutdownIdentity)
            withContext(NonCancellable){
                val fresh=CompletableDeferred<Unit>()
                if(shutdown.compareAndSet(null,fresh)){
                    val work=synchronized(hookLock){admitted=false;val work=hook?.stop to shutdownGate;hook=null;shutdownGate=null;work}
                    mutableActive.value=false
                    try{if(work.first!=null){work.second?.invoke();withContext(InputShutdownCall(shutdownIdentity,sessionIdentity)){checkNotNull(work.first).invoke()}};fresh.complete(Unit)}
                    catch(error:Throwable){fresh.completeExceptionally(error)}
                }
                checkNotNull(shutdown.value).await()
            }
        }
        override suspend fun closeAndJoin(){
            checkInputShutdownReentry(shutdownIdentity)
            withContext(NonCancellable){
                val fresh = CompletableDeferred<Unit>()
                if (completion.compareAndSet(null,fresh)) {
                    val session=owner.getAndSet(null)
                    mutableActive.value=false
                    var failure:Throwable?=null
                    try{stopInputAndJoin()}catch(error:Throwable){failure=error}
                    try{session?.release(this@InputLease)}catch(error:Throwable){if(failure==null)failure=error else if(failure!==error)failure?.addSuppressed(error)}
                    failure?.let{fresh.completeExceptionally(it)}?:fresh.complete(Unit)
                }
                checkNotNull(completion.value).await()
            }
        }
    }
}
