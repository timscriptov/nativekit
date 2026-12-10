package com.mcal.audio

import com.mcal.runtime.AsyncCloseable
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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
public interface AudioSession : AsyncCloseable {
    public val capabilities: AudioSessionCapabilities
    public val state: StateFlow<AudioSessionState>
    public val microphonePermission: StateFlow<AudioMicrophonePermission>
    public suspend fun configure(options: AudioSessionOptions)
    public suspend fun activate()
    public suspend fun deactivate()
    public suspend fun requestMicrophonePermission(): AudioMicrophonePermission
}
internal interface AudioSessionDriver {
    val capabilities: AudioSessionCapabilities
    val microphonePermission: StateFlow<AudioMicrophonePermission>
    suspend fun configure(options: AudioSessionOptions, input: Boolean)
    suspend fun activate()
    suspend fun deactivate()
    suspend fun requestMicrophonePermission(): AudioMicrophonePermission
    suspend fun close()
}
internal open class DefaultAudioSessionDriver : AudioSessionDriver {
    override val capabilities = AudioSessionCapabilities(false, false, false, false)
    override val microphonePermission: StateFlow<AudioMicrophonePermission> = MutableStateFlow(AudioMicrophonePermission.Unknown).asStateFlow()
    override suspend fun configure(options: AudioSessionOptions, input: Boolean) {
        if (options != AudioSessionOptions()) throw AudioException(AudioFailure.Unsupported, "This OS does not expose the requested audio session category or route controls")
    }
    override suspend fun activate() {}
    override suspend fun deactivate() {}
    override suspend fun requestMicrophonePermission(): AudioMicrophonePermission = throw AudioException(AudioFailure.Unsupported, "Microphone permission is controlled by this SDK host or OS")
    override suspend fun close() {}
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
    private var options = AudioSessionOptions()
    private var input = false
    private val notificationEpoch = atomic(0L)
    private val interruptionDrain = atomic<Job?>(null)
    private val notificationLock = SynchronizedObject()
    private val driver = createDriver { value ->
        notificationEpoch.incrementAndGet()
        mutableState.update { if (it == AudioSessionState.Closed) it else value }
        if (mutableState.value != AudioSessionState.Closed && value is AudioSessionState.Interrupted && !value.resumeAllowed) synchronized(notificationLock) {
            if (interruptionDrain.value?.isCompleted != false) {
                val drain = scope.launch(start = CoroutineStart.LAZY) {
                    try { gate.withLock { stopStreams() } }
                    catch (error: CancellationException) { throw error }
                    catch (error: Throwable) {
                        val failure = error as? AudioException ?: AudioException(AudioFailure.Backend, "Interrupted audio teardown failed", error)
                        mutableState.update { if (it == AudioSessionState.Closed) it else AudioSessionState.Failed(failure) }
                    }
                }
                interruptionDrain.value = drain; drain.start()
            }
        }
    }
    override val capabilities: AudioSessionCapabilities get() = driver.capabilities
    override val microphonePermission: StateFlow<AudioMicrophonePermission> get() = driver.microphonePermission
    private fun alive() { if (mutableState.value == AudioSessionState.Closed) throw closed() }
    private suspend fun <T> owned(block: suspend () -> T): T {
        val task = scope.async(start = CoroutineStart.UNDISPATCHED) { block() }
        try { return task.await() } finally { task.cancel() }
    }
    override suspend fun configure(options: AudioSessionOptions) { owned { gate.withLock {
        alive(); driver.configure(options, input); this.options = options
    } } }
    private suspend fun awaitInterruption() {
        while (true) {
            val drain = interruptionDrain.value ?: return
            drain.join()
            if (interruptionDrain.value === drain) return
        }
    }
    override suspend fun activate() { owned { awaitInterruption(); gate.withLock { alive(); activateLocked() } } }
    private suspend fun activateLocked() {
        val epoch = notificationEpoch.value
        driver.configure(options, input); driver.activate()
        if (notificationEpoch.value != epoch && mutableState.value is AudioSessionState.Interrupted)
            throw AudioException(AudioFailure.Interrupted, "Audio session was interrupted during activation")
        mutableState.value = AudioSessionState.Active
    }
    internal suspend fun <T> open(input: Boolean, block: suspend () -> T): T {
        alive()
        // Permission waits belong to the runtime's tracked pending-open job. They must
        // not block unrelated playback or the browser's synchronous user activation.
        if (input && capabilities.microphonePermissionRequest && driver.requestMicrophonePermission() != AudioMicrophonePermission.Granted)
            throw AudioException(AudioFailure.PermissionDenied, "Microphone permission was denied")
        awaitInterruption()
        gate.withLock {
            alive()
            this.input = this.input || input
            if (activateBeforeOpen) activateLocked() else mutableState.value = AudioSessionState.Active
        }
        currentCoroutineContext().ensureActive()
        return block()
    }
    override suspend fun requestMicrophonePermission(): AudioMicrophonePermission = owned {
        alive(); driver.requestMicrophonePermission()
    }
    override suspend fun deactivate() { owned { gate.withLock {
        alive(); stopStreams(); driver.deactivate(); input = false; mutableState.value = AudioSessionState.Inactive
    } } }
    override suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
        val fresh = CompletableDeferred<Unit>()
        if (!completion.compareAndSet(null, fresh)) { checkNotNull(completion.value).await(); return@withContext }
        mutableState.value = AudioSessionState.Closed
        scope.cancel()
        var failure: Throwable? = null
        suspend fun dispose(block: suspend () -> Unit) {
            try { block() } catch (error: Throwable) {
                if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error)
            }
        }
        // Cancel tracked opens before taking their preparation gate: a delayed focus
        // grant or OS permission dialog must not prevent joined session teardown.
        dispose { stopStreams() }
        dispose { scope.coroutineContext[Job]?.join() }
        dispose { gate.withLock { driver.close() } }
        failure?.let { fresh.completeExceptionally(it) } ?: fresh.complete(Unit)
        fresh.await()
    }
}
