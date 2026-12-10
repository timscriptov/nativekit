@file:OptIn(com.mcal.audio.AudioHostApi::class)
package com.mcal.audio

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.*

/** SDK host callbacks marshal to the owning Android UI dispatcher. */
internal class AndroidFocusBroker(
    val request: suspend (Long, Boolean) -> Int,
    val abandon: suspend (Long) -> Unit,
) {
    var attached = true
}
internal object AndroidAudioFocus {
    val lock = SynchronizedObject()
    private val sequence = atomic(1L)
    private var broker: AndroidFocusBroker? = null
    private val clients = mutableMapOf<Long, AndroidFocusDriver>()
    fun install(request: suspend (Long, Boolean) -> Int, abandon: suspend (Long) -> Unit): AutoCloseable {
        val binding = AndroidFocusBroker(request, abandon)
        synchronized(lock) {
            check(broker == null) { "Android audio focus host is already installed" }
            broker = binding
        }
        return AutoCloseable {
            val detached = synchronized(lock) {
                if (broker !== binding) return@AutoCloseable
                binding.attached = false; broker = null
                clients.values.toList().also { clients.clear() }
            }
            for (client in detached) client.detached()
        }
    }
    fun register(client: AndroidFocusDriver): Pair<Long, AndroidFocusBroker> = synchronized(lock) {
        val binding = broker ?: throw AudioException(AudioFailure.Unsupported, "NativeKit Android audio focus host is unavailable")
        val token = sequence.getAndIncrement()
        if (token <= 0) throw AudioException(AudioFailure.Limit, "Android audio focus token space exhausted")
        clients[token] = client
        token to binding
    }
    fun remove(token: Long) { synchronized(lock) { clients.remove(token) } }
    fun changed(token: Long, change: Int) {
        val client = synchronized(lock) { clients[token] }
        client?.changed(token, change)
    }
    fun attached(binding: AndroidFocusBroker): Boolean = synchronized(lock) { binding.attached && broker === binding }
}
internal class AndroidFocusDriver(private val notify: (AudioSessionState) -> Unit) : DefaultAudioSessionDriver() {
    override val capabilities = AudioSessionCapabilities(true, false, false, true)
    private val gate = SynchronizedObject()
    private var focused = false
    private var recording = false
    private var closed = false
    private var token: Long? = null
    private var broker: AndroidFocusBroker? = null
    private var pending: CompletableDeferred<Unit>? = null
    override suspend fun configure(options: AudioSessionOptions, input: Boolean) {
        if (options.mixWithOthers || options.defaultToSpeaker || options.allowBluetooth)
            throw AudioException(AudioFailure.Unsupported, "Android session route/mixing options are unavailable")
        synchronized(gate) {
            if (closed) throw closed()
            recording = input || options.category == AudioSessionCategory.PlayAndRecord
        }
    }
    override suspend fun activate() {
        if (synchronized(gate) { token != null && focused && !closed }) return
        deactivate()
        val wait = synchronized(gate) {
            if (closed) throw closed()
            CompletableDeferred<Unit>().also { pending = it }
        }
        val registration = AndroidAudioFocus.register(this)
        synchronized(gate) { token = registration.first; broker = registration.second }
        try {
            val result = registration.second.request(registration.first, recording)
            if (!AndroidAudioFocus.attached(registration.second)) throw AudioException(AudioFailure.Interrupted, "Android audio focus host detached")
            when (result) {
                1 -> { synchronized(gate) { focused = true }; wait.complete(Unit) }
                0 -> Unit // AUDIOFOCUS_REQUEST_DELAYED: wait for the real listener callback.
                else -> wait.completeExceptionally(AudioException(AudioFailure.DeviceBusy, "Android audio focus request denied"))
            }
            wait.await()
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                try { deactivate() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
            }
            throw error
        }
    }
    fun changed(token: Long, change: Int) {
        val wait = synchronized(gate) {
            if (closed || this.token != token) return
            if (change == 1) focused = true else if (change == -1 || change == -2 || change == -3) focused = false
            pending
        }
        if (change == 1) {
            if (wait != null && !wait.isCompleted) wait.complete(Unit)
            else notify(AudioSessionState.Interrupted(true))
        } else if (change == -1 || change == -2 || change == -3) {
            wait?.completeExceptionally(AudioException(AudioFailure.Interrupted, "Android audio focus was lost"))
            notify(AudioSessionState.Interrupted(false))
        }
    }
    fun detached() {
        val wait = synchronized(gate) { focused = false; broker = null; token = null; pending.also { pending = null } }
        wait?.completeExceptionally(AudioException(AudioFailure.Interrupted, "Android audio focus host detached"))
        notify(AudioSessionState.Interrupted(false))
    }
    override suspend fun deactivate() {
        val old = synchronized(gate) {
            val old = token?.let { it to broker }
            token = null; broker = null; focused = false
            pending?.cancel(); pending = null
            old
        }
        if (old != null) {
            AndroidAudioFocus.remove(old.first)
            val binding = old.second
            if (binding != null && AndroidAudioFocus.attached(binding)) binding.abandon(old.first)
        }
    }
    override suspend fun close() {
        synchronized(gate) { if (closed) return; closed = true }
        deactivate()
    }
}
