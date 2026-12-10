package com.mcal.audio

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.*

public sealed interface AudioDeviceEvent {
    public data class Changed(public val catalog: AudioDeviceCatalog) : AudioDeviceEvent
    public data class Failed(public val error: AudioException) : AudioDeviceEvent
    public data object Closed : AudioDeviceEvent
}
internal val emptyAudioDeviceCatalog: StateFlow<AudioDeviceCatalog?> = MutableStateFlow<AudioDeviceCatalog?>(null).asStateFlow()
internal val emptyAudioDeviceEvents: SharedFlow<AudioDeviceEvent> = MutableSharedFlow<AudioDeviceEvent>().asSharedFlow()

/** One bounded observer owned and joined by the runtime scope. Device generations may
 * increase on refresh without any device change; only meaningful changes are published.
 */
internal class AudioDeviceMonitor(scope: CoroutineScope, private val query: suspend () -> AudioDeviceCatalog) {
    private val current = MutableStateFlow<AudioDeviceCatalog?>(null)
    val catalog: StateFlow<AudioDeviceCatalog?> = current.asStateFlow()
    private val changes = MutableSharedFlow<AudioDeviceEvent>(replay = 1, extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: SharedFlow<AudioDeviceEvent> = changes.asSharedFlow()
    private val lock = SynchronizedObject()
    private var ended = false
    private val job = scope.launch(start = CoroutineStart.LAZY) {
        var failed = false
        while (isActive) {
            try { publish(query()); failed = false }
            catch (error: CancellationException) { throw error }
            catch (error: Throwable) {
                if (!failed) synchronized(lock) { if (!ended) changes.tryEmit(AudioDeviceEvent.Failed(error as? AudioException ?: AudioException(AudioFailure.Backend, "Audio device monitoring failed", error))) }
                failed = true
            }
            delay(1000)
        }
    }
    fun start() { job.start() }
    fun publish(value: AudioDeviceCatalog) { synchronized(lock) {
        if (ended) return
        val old = current.value
        if (old == null || old.host != value.host || old.devices != value.devices || old.truncated != value.truncated) {
            current.value = value; changes.tryEmit(AudioDeviceEvent.Changed(value))
        }
    }
    }
    fun close() { synchronized(lock) { if (!ended) { ended = true; job.cancel(); changes.tryEmit(AudioDeviceEvent.Closed) } } }
}
