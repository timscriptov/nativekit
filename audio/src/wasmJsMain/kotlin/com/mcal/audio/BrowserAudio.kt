@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.audio

import kotlin.js.*
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import org.khronos.webgl.*

internal actual suspend fun openPlatformAudio(options: AudioRuntimeOptions): AudioRuntime = BrowserAudio(options).also {
    if (!it.bridge.available) { it.closeAndJoin(); throw AudioException(AudioFailure.Unsupported, "Secure WebAudio/AudioWorklet is unavailable") }
}
private class BrowserPulse {
    private val generation = MutableStateFlow(0L)
    val value get() = generation.value
    fun signal() { generation.update { it + 1 } }
    suspend fun changed(previous: Long) { generation.first { it != previous } }
}
private class BrowserAudio(options: AudioRuntimeOptions) : AudioRuntime {
    val pulse = BrowserPulse()
    val bridge = browserAudioRuntime(options.maximumDevices) { pulse.signal() }
    override val capabilities = AudioCapabilities(bridge.available, bridge.input, bridge.inputSelection, bridge.outputSelection, true)
    val lifetime = AudioLifetime(options)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    override val session = SdkAudioSession(scope, { lifetime.closeChildren() }, activateBeforeOpen = false) { _ -> object : DefaultAudioSessionDriver() {
        override val policyActive:Boolean get()=bridge.active()
        override suspend fun activate() { if (!bridge.activate().await().toBoolean()) throw AudioException(AudioFailure.Interrupted, "Browser audio requires user activation") }
    } }
    private val deviceGate = Mutex()
    private val deviceMonitor = AudioDeviceMonitor(scope) { devices(false) }
    override val deviceCatalog: StateFlow<AudioDeviceCatalog?> get() = deviceMonitor.catalog
    override val deviceEvents: SharedFlow<AudioDeviceEvent> get() = deviceMonitor.events
    init { deviceMonitor.start() }
    override fun nowNanos(): Long { lifetime.alive(); return bridge.now().toLong() }
    override suspend fun activate(): Boolean {
        lifetime.alive()
        return try { session.activate(); true } catch (error: AudioException) {
            if (error.kind == AudioFailure.Interrupted) false else throw error
        }
    }
    override suspend fun devices(refresh: Boolean): AudioDeviceCatalog = deviceGate.withLock {
        lifetime.alive()
        val text = try { bridge.devices(refresh).await().toString() } catch (error: CancellationException) { throw error } catch (error: Throwable) {
            lifetime.alive(); throw AudioException(AudioFailure.Backend, "Browser device enumeration failed", error)
        }
        lifetime.alive(); audioDevices(Json.parseToJsonElement(text).jsonObject).also(deviceMonitor::publish)
    }
    private suspend fun stream(input: Boolean, options: AudioStreamOptions): BrowserAudioStream = openAudio(lifetime, scope, options) { lease ->
        session.openStream(input) { inputPolicy ->
        var stream: BrowserAudioStream? = null
        try {
            val request = buildJsonObject {
                put("queueFrames",options.queueFrames);options.deviceId?.let { put("deviceId",it) }
                options.sampleRate?.let { put("sampleRate",it) };options.channels?.let { put("channels",it) }
            }.toString()
            stream = lifetime.create { BrowserAudioStream(this,bridge.stream(input,request),lease,inputPolicy) }
            stream.initialize();stream
        } catch (error: Throwable) { withContext(NonCancellable) { stream?.closeAndJoin() };throw error }
    }
    }
    override suspend fun openOutput(options: AudioStreamOptions): AudioOutput = stream(false,options)
    override suspend fun openMixer(options: AudioMixerOptions): AudioMixer = openAudioMixer(lifetime, scope, options) { openOutput(options.output) }
    override suspend fun openInput(options: AudioStreamOptions): AudioInput = stream(true,options)
    override suspend fun closeAndJoin() = lifetime.close(before = { deviceMonitor.close();scope.cancel();pulse.signal() }) {
        scope.coroutineContext[Job]?.join();session.closeAndJoin();bridge.close().await()
    }
}
private class BrowserAudioStream(private val owner: BrowserAudio, private val bridge: AudioJsStream, private val lease: AudioLease, private val inputPolicy: AudioInputLease?) : AudioOutput, AudioInput {
    private lateinit var metadata: AudioHead
    override val format: PcmFormat get() = metadata.format
    override val deviceId: String get() = metadata.deviceId
    override val queueFrames: Int get() = metadata.queueFrames
    override val callbackFrames: Int? get() = metadata.callbackFrames
    private val completion = atomic<CompletableDeferred<Unit>?>(null)
    private val gate = Mutex()
    private val mutableState = MutableStateFlow<AudioStreamState>(AudioStreamState.Suspended)
    override val state: StateFlow<AudioStreamState> = mutableState.asStateFlow()
    private val observer = owner.scope.launch(start = CoroutineStart.LAZY) {
        while (isActive) {
            val previous = owner.pulse.value
            updateState()
            if (bridge.state() >= 4) return@launch
            owner.pulse.changed(previous)
        }
    }
    private fun updateState() {
        mutableState.value = when (bridge.state()) {
            1 -> AudioStreamState.Running; 4 -> AudioStreamState.Closed
            5 -> AudioStreamState.Failed(failure()); else -> AudioStreamState.Suspended
        }
    }
    private fun failure() = bridge.failure()?.let(::audioFailure) ?: closed()
    private fun alive() {
        if (completion.value != null || owner.lifetime.isClosing) throw closed()
        if (bridge.state() >= 4) throw failure()
    }
    suspend fun initialize() {
        bridge.opened().await().error?.let { throw audioFailure(it) }
        currentCoroutineContext().ensureActive();alive()
        metadata = audioHead(Json.parseToJsonElement(bridge.head()).jsonObject);updateState();observer.start()
    }
    // This synchronous JS snapshot must remain available while write/drain waits for activation.
    override suspend fun stats(): AudioStats { alive(); return audioStats(Json.parseToJsonElement(bridge.stats()).jsonObject) }
    override suspend fun write(samples: FloatArray, offsetFrames: Int, frames: Int): Int {
        requireFrames(samples,format.channels,offsetFrames,frames);requireFinite(samples,format.channels,offsetFrames,frames)
        return gate.withLock {
            alive();if(frames==0)return@withLock 0
            while(true){
                val previous=owner.pulse.value;currentCoroutineContext().ensureActive();alive()
                val count=minOf(frames,512)
                val data=Float32Array(count*format.channels)
                for(i in 0 until count*format.channels)data[i]=samples[offsetFrames*format.channels+i]
                val accepted=bridge.write(data)
                if(accepted<0)throw failure()
                if(accepted>0)return@withLock accepted
                owner.pulse.changed(previous)
            }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        }
    }
    override suspend fun read(destination: FloatArray, offsetFrames: Int, frames: Int): AudioRead {
        requireFrames(destination,format.channels,offsetFrames,frames)
        return gate.withLock {
            alive();if(frames==0)return@withLock AudioRead(0,0,0,0)
            while(true){
                val previous=owner.pulse.value;currentCoroutineContext().ensureActive();alive()
                val result=bridge.read(minOf(frames,16384))
                if(result.frames<0)throw failure()
                if(result.frames>0){
                    val data=checkNotNull(result.data)
                    for(i in 0 until result.frames*format.channels)destination[offsetFrames*format.channels+i]=data[i]
                    return@withLock AudioRead(result.frames,result.position.toLong(),result.stamp.toLong(),result.skipped.toLong())
                }
                owner.pulse.changed(previous)
            }
            @Suppress("UNREACHABLE_CODE") error("unreachable")
        }
    }
    override suspend fun drain(): Unit = gate.withLock {
        alive();val target=audioStats(Json.parseToJsonElement(bridge.stats()).jsonObject).submittedFrames
        while(true){
            val previous=owner.pulse.value;currentCoroutineContext().ensureActive();alive()
            if(audioStats(Json.parseToJsonElement(bridge.stats()).jsonObject).processedFrames>=target)return@withLock
            owner.pulse.changed(previous)
        }
    }
    override suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
        val fresh=CompletableDeferred<Unit>()
        if(!completion.compareAndSet(null,fresh)){checkNotNull(completion.value).await();return@withContext}
        try{
            val closed=bridge.close();owner.pulse.signal();observer.cancelAndJoin()
            gate.withLock { closed.await();updateState() }
            inputPolicy?.closeAndJoin()
            owner.lifetime.retire(this@BrowserAudioStream);lease.release();fresh.complete(Unit)
        }catch(error:Throwable){
            try { inputPolicy?.closeAndJoin() } catch(close:Throwable){if(error!==close)error.addSuppressed(close)}
            fresh.completeExceptionally(error);throw error
        }
        Unit
    }
}
