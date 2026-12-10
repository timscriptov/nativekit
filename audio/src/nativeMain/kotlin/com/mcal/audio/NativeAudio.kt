@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.audio

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class AudioPulse {
    private val generation = MutableStateFlow(0L)
    val value: Long get() = generation.value
    fun signal() { generation.update { it + 1 } }
    suspend fun changed(previous: Long) { generation.first { it != previous } }
}
private fun wakeAudio(data: COpaquePointer?) { data?.asStableRef<AudioPulse>()?.get()?.signal() }
internal actual suspend fun openPlatformAudio(options: AudioRuntimeOptions): AudioRuntime {
    val library = openAudioLibrary()
    var instance: NativeAudio? = null
    try {
        val abi = NativeAudioAbi(library)
        instance = NativeAudio(abi, abi.create(options), options)
        instance.initialize(); return instance
    } catch (error: Throwable) {
        withContext(NonCancellable) { try { instance?.closeAndJoin() ?: library.close() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) } }
        throw error
    }
}
internal class NativeAudio(val abi: NativeAudioAbi, val id: ULong, options: AudioRuntimeOptions) : AudioRuntime {
    override val capabilities = AudioCapabilities(true, true, true, true, false)
    val lifetime = AudioLifetime(options)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    override val session = SdkAudioSession(scope, { lifetime.closeChildren() }) { changed -> platformAudioSessionDriver(changed) }
    val pulse = AudioPulse()
    private val reference = StableRef.create(pulse)
    private val deviceLock = Mutex()
    private val deviceMonitor = AudioDeviceMonitor(scope) { devices(true) }
    override val deviceCatalog: StateFlow<AudioDeviceCatalog?> get() = deviceMonitor.catalog
    override val deviceEvents: SharedFlow<AudioDeviceEvent> get() = deviceMonitor.events
    private val clockLock = SynchronizedObject()
    private var registered = false
    suspend fun initialize() {
        abi.setWake(id, staticCFunction(::wakeAudio), reference.asCPointer()); registered = true
        while (true) {
            currentCoroutineContext().ensureActive()
            val previous = pulse.value
            when (abi.state(id)) { 0 -> pulse.changed(previous); 1 -> { deviceMonitor.start(); return }; 4 -> throw abi.failure(id); else -> throw closed() }
        }
    }
    override fun nowNanos(): Long = synchronized(clockLock) { lifetime.alive(); abi.now(id) }
    override suspend fun activate(): Boolean { lifetime.alive(); session.activate(); return true }
    override suspend fun devices(refresh: Boolean): AudioDeviceCatalog = deviceLock.withLock {
        lifetime.alive()
        val old = checkNotNull(abi.devices(id))
        if (!refresh) { deviceMonitor.publish(old); return@withLock old }
        abi.refresh(id)
        while (true) {
            val previous = pulse.value
            currentCoroutineContext().ensureActive(); lifetime.alive()
            if (abi.state(id) == 4) throw abi.failure(id)
            val result = checkNotNull(abi.devices(id))
            if (result.generation > old.generation) { deviceMonitor.publish(result); return@withLock result }
            pulse.changed(previous)
        }
        @Suppress("UNREACHABLE_CODE") error("unreachable")
    }
    private suspend fun stream(input: Boolean, options: AudioStreamOptions): NativeAudioStream = openAudio(lifetime, scope, options) { lease ->
        session.openStream(input) { inputPolicy ->
        var stream: NativeAudioStream? = null
        try {
            stream = lifetime.create { NativeAudioStream(this, abi.open(id, input, options), lease, inputPolicy) }
            stream.initialize(); stream
        } catch (error: Throwable) {
            withContext(NonCancellable) { stream?.closeAndJoin() }
            throw error
        }
    }
    }
    override suspend fun openOutput(options: AudioStreamOptions): AudioOutput = stream(false, options)
    override suspend fun openMixer(options: AudioMixerOptions): AudioMixer = openAudioMixer(lifetime, scope, options) { openOutput(options.output) }
    override suspend fun openInput(options: AudioStreamOptions): AudioInput = stream(true, options)
    override suspend fun closeAndJoin() = lifetime.close(before = { deviceMonitor.close(); scope.cancel(); abi.close(id); pulse.signal() }) {
        scope.coroutineContext[Job]?.join()
        session.closeAndJoin()
        deviceLock.withLock {
            while (true) {
                val previous = pulse.value
                if (abi.close(id)) break
                if (!registered || abi.state(id) >= 3) delay(1) else pulse.changed(previous)
            }
            synchronized(clockLock) {
                check(abi.release(id)) { "Audio runtime retained an owned stream after teardown" }
                reference.dispose(); abi.library.close()
            }
        }
    }
}
private class NativeAudioStream(private val owner: NativeAudio, private val id: ULong, private val lease: AudioLease, private val inputPolicy: AudioInputLease?) : AudioOutput, AudioInput {
    private val abi get() = owner.abi
    private lateinit var metadata: AudioHead
    override val format: PcmFormat get() = metadata.format
    override val deviceId: String get() = metadata.deviceId
    override val queueFrames: Int get() = metadata.queueFrames
    override val callbackFrames: Int? get() = metadata.callbackFrames
    private val mutableState = MutableStateFlow<AudioStreamState>(AudioStreamState.Suspended)
    override val state: StateFlow<AudioStreamState> = mutableState.asStateFlow()
    private val completion = atomic<CompletableDeferred<Unit>?>(null)
    private val gate = Mutex()
    private val queryLock = SynchronizedObject()
    private val observer = owner.scope.launch(start = CoroutineStart.LAZY) {
        try {
            while (isActive) {
                val previous = owner.pulse.value
                when (abi.streamState(id)) {
                    4 -> { mutableState.value = AudioStreamState.Closed; return@launch }
                    5 -> { abi.head(id); throw AudioException(AudioFailure.Backend, "Audio device failed") }
                }
                owner.pulse.changed(previous)
            }
        } catch (error: CancellationException) { throw error }
        catch (error: Throwable) { mutableState.value = AudioStreamState.Failed(error as? AudioException ?: AudioException(AudioFailure.Internal,"Audio state observer failed",error)) }
    }
    suspend fun initialize() {
        while (true) {
            val previous = owner.pulse.value
            currentCoroutineContext().ensureActive(); alive()
            abi.head(id)?.let { metadata = it; mutableState.value = AudioStreamState.Running; observer.start(); return }
            owner.pulse.changed(previous)
        }
    }
    private fun alive() { if (completion.value != null || owner.lifetime.isClosing) throw closed() }
    override suspend fun stats(): AudioStats = synchronized(queryLock) { alive(); abi.stats(id) }
    override suspend fun write(samples: FloatArray, offsetFrames: Int, frames: Int): Int {
        requireFrames(samples, format.channels, offsetFrames, frames); requireFinite(samples, format.channels, offsetFrames, frames)
        return gate.withLock {
            alive(); if (frames == 0) return@withLock 0
            while (true) {
                val previous = owner.pulse.value
                currentCoroutineContext().ensureActive(); alive()
                val count = abi.write(id, samples, offsetFrames * format.channels, minOf(frames, 16384))
                if (count > 0) return@withLock count
                owner.pulse.changed(previous)
            }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        }
    }
    override suspend fun read(destination: FloatArray, offsetFrames: Int, frames: Int): AudioRead {
        requireFrames(destination, format.channels, offsetFrames, frames)
        return gate.withLock {
            alive(); if (frames == 0) return@withLock AudioRead(0,0,0,0)
            while (true) {
                val previous = owner.pulse.value
                currentCoroutineContext().ensureActive(); alive()
                val result = abi.read(id, destination, offsetFrames * format.channels, minOf(frames, 16384))
                if (result.frames > 0) return@withLock result
                owner.pulse.changed(previous)
            }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        }
    }
    override suspend fun drain(): Unit = gate.withLock {
        alive(); val target = abi.stats(id).submittedFrames
        while (true) {
            val previous = owner.pulse.value
            currentCoroutineContext().ensureActive(); alive()
            abi.head(id) // Surface device failures even if its queue has stopped progressing.
            if (abi.stats(id).processedFrames >= target) return@withLock
            owner.pulse.changed(previous)
        }
    }
    override suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
        val fresh = CompletableDeferred<Unit>()
        if (!completion.compareAndSet(null, fresh)) { checkNotNull(completion.value).await(); return@withContext }
        try {
            abi.stop(id); owner.pulse.signal(); observer.cancelAndJoin()
            gate.withLock {
                while (true) { val previous = owner.pulse.value; if (abi.finished(id)) break; owner.pulse.changed(previous) }
                synchronized(queryLock) { check(abi.drop(id)) }
            }
            if (mutableState.value !is AudioStreamState.Failed) mutableState.value = AudioStreamState.Closed
            inputPolicy?.closeAndJoin()
            owner.lifetime.retire(this@NativeAudioStream); lease.release(); fresh.complete(Unit)
        } catch (error: Throwable) {
            try { inputPolicy?.closeAndJoin() } catch (close: Throwable) { if (error !== close) error.addSuppressed(close) }
            fresh.completeExceptionally(error); throw error
        }
        Unit
    }
}
