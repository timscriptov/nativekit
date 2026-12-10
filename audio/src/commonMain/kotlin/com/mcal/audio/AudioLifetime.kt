package com.mcal.audio

import com.mcal.runtime.AsyncCloseable
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.*

internal class AudioLifetime(private val options: AudioRuntimeOptions) {
    private val lock = SynchronizedObject()
    private val children = mutableListOf<AsyncCloseable>()
    private var completion: CompletableDeferred<Unit>? = null
    private var bytes = 0
    private var streams = 0
    private var pendingOpens = 0
    val isClosing: Boolean get() = synchronized(lock) { completion != null }
    fun alive() { if (isClosing) throw closed() }
    fun <T : AsyncCloseable> create(block: () -> T): T = synchronized(lock) {
        if (completion != null) throw closed()
        block().also { children += it }
    }
    fun reserve(request: AudioStreamOptions): AudioLease = synchronized(lock) {
        if (completion != null) throw closed()
        val amount = request.reservedBytes
        if (streams >= options.maximumStreams || amount > options.maximumBufferBytes - bytes)
            throw AudioException(AudioFailure.Limit, "Audio streams exceed their count or PCM storage budget")
        streams++; bytes += amount
        AudioLease { synchronized(lock) { streams--; bytes -= amount } }
    }
    fun reserveBytes(amount: Long): AudioLease = synchronized(lock) {
        if (completion != null) throw closed()
        require(amount >= 0)
        if (amount > options.maximumBufferBytes - bytes) throw AudioException(AudioFailure.Limit, "Audio storage budget exceeded")
        bytes += amount.toInt()
        AudioLease { synchronized(lock) { bytes -= amount.toInt() } }
    }
    fun reservePending(): AudioLease = synchronized(lock) {
        if (completion != null) throw closed()
        if (pendingOpens >= 64) throw AudioException(AudioFailure.Limit, "Too many pending audio opens")
        pendingOpens++
        AudioLease { synchronized(lock) { pendingOpens-- } }
    }
    fun retire(resource: AsyncCloseable) { synchronized(lock) { children.removeAll { it === resource } } }
    suspend fun closeChildren() = withContext(NonCancellable) {
        var failure: Throwable? = null
        for (resource in synchronized(lock) { children.asReversed().toList() }) {
            try { resource.closeAndJoin() }
            catch (error: Throwable) { if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error) }
        }
        failure?.let { throw it }
    }
    suspend fun close(before: () -> Unit, after: suspend () -> Unit) = withContext(NonCancellable) {
        var first = false
        val done = synchronized(lock) { completion ?: CompletableDeferred<Unit>().also { completion = it; first = true } }
        if (first) {
            var failure: Throwable? = null
            suspend fun dispose(block: suspend () -> Unit) {
                try { block() } catch (error: Throwable) { if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error) }
            }
            dispose { before() }
            for (resource in synchronized(lock) { children.asReversed().toList() }) dispose { resource.closeAndJoin() }
            dispose { after() }
            synchronized(lock) { children.clear() }
            failure?.let { done.completeExceptionally(it) } ?: done.complete(Unit)
        }
        done.await()
    }
}
internal class AudioLease(private val releaseSlot: () -> Unit) {
    private val released = atomic(false)
    fun release() { if (released.compareAndSet(false, true)) releaseSlot() }
}
private class PendingAudio<T : AsyncCloseable>(val task: Deferred<T>, val lease: AudioLease?, val result: kotlinx.atomicfu.AtomicRef<T?>, val pendingSlot: AudioLease? = null) : AsyncCloseable {
    override suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
        try { task.cancel(); task.join(); result.getAndSet(null)?.closeAndJoin(); Unit }
        finally { lease?.release(); pendingSlot?.release() }
    }
}
internal suspend fun <T : AudioStream> openAudio(lifetime: AudioLifetime, scope: CoroutineScope, options: AudioStreamOptions, block: suspend (AudioLease) -> T): T {
    val pending = lifetime.create {
        val lease = lifetime.reserve(options)
        val result = atomic<T?>(null)
        try { PendingAudio(scope.async(start = CoroutineStart.LAZY) { block(lease).also { result.value = it } }, lease, result) }
        catch (error: Throwable) { lease.release(); throw error }
    }
    return awaitAudio(lifetime, pending)
}
internal suspend fun <T : AsyncCloseable> openAudioResource(lifetime: AudioLifetime, scope: CoroutineScope, block: suspend () -> T): T {
    val pending = lifetime.create {
        val slot = lifetime.reservePending()
        val result = atomic<T?>(null)
        try { PendingAudio(scope.async(start = CoroutineStart.LAZY) { block().also { result.value = it } }, null, result, slot) }
        catch (error: Throwable) { slot.release(); throw error }
    }
    return awaitAudio(lifetime, pending)
}
private suspend fun <T : AsyncCloseable> awaitAudio(lifetime: AudioLifetime, pending: PendingAudio<T>): T {
    try { pending.task.start(); return pending.task.await() }
    catch (error: Throwable) {
        withContext(NonCancellable) { try { pending.closeAndJoin() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) } }
        throw error
    } finally { lifetime.retire(pending); pending.pendingSlot?.release() }
}
