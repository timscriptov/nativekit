package com.mcal.net

import com.mcal.runtime.AsyncCloseable
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore

/** Completed responses retire from this registry; long-lived clients retain no closed calls. */
internal class ClientLifetime(private val maximum: Int) {
    private val lock = SynchronizedObject()
    private val children = mutableListOf<AsyncCloseable>()
    private val slots = Semaphore(maximum)
    private var completion: CompletableDeferred<Unit>? = null
    val isClosing: Boolean get() = synchronized(lock) { completion != null }
    fun <T : AsyncCloseable> create(block: () -> T): T = synchronized(lock) {
        if (completion != null) throw closed()
        block().also { children += it }
    }
    fun <T : AsyncCloseable> createOrNull(block: () -> T?): T? = synchronized(lock) {
        if (completion != null) throw closed()
        block()?.also { children += it }
    }
    fun reserve(): ResponseLease {
        if (!slots.tryAcquire()) throw NetworkException(NetworkFailure.Limit, "Too many open network resources")
        return ResponseLease(slots)
    }
    fun retire(child: AsyncCloseable) { synchronized(lock) { children.removeAll { it === child } } }
    suspend fun close(before: () -> Unit, after: suspend () -> Unit) = withContext(NonCancellable) {
        var first = false
        val done = synchronized(lock) { completion ?: CompletableDeferred<Unit>().also { completion = it; first = true } }
        if (first) {
            var failure: Throwable? = null
            suspend fun dispose(block: suspend () -> Unit) {
                try { block() } catch (error: Throwable) { if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error) }
            }
            dispose { before() }
            val snapshot = synchronized(lock) { children.asReversed().toList() }
            for (child in snapshot) dispose { child.closeAndJoin() }
            dispose { after() }
            synchronized(lock) { children.clear() }
            failure?.let { done.completeExceptionally(it) } ?: done.complete(Unit)
        }
        done.await()
    }
}
internal interface HttpCallResource : AsyncCloseable
internal class ResponseLease(private val slots: Semaphore) {
    private val released = atomic(false)
    fun release() { if (released.compareAndSet(false, true)) slots.release() }
}
internal class PendingResponse<T : AsyncCloseable>(val task: Deferred<T>, val lease: ResponseLease) : AsyncCloseable {
    override suspend fun closeAndJoin() = withContext(NonCancellable) {
        try { task.cancel(); task.join(); if (!task.isCancelled) task.await().closeAndJoin() }
        finally { lease.release() }
    }
}
internal suspend fun <T : AsyncCloseable> runRequest(lifetime: ClientLifetime, scope: CoroutineScope, block: suspend (ResponseLease) -> T): T {
    val pending = lifetime.create {
        val lease = lifetime.reserve()
        try { PendingResponse(scope.async(start = CoroutineStart.LAZY) { block(lease) }, lease) }
        catch (error: Throwable) { lease.release(); throw error }
    }
    try { pending.task.start(); return pending.task.await() }
    catch (error: Throwable) {
        withContext(NonCancellable) { try { pending.closeAndJoin() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) } }
        throw error
    } finally { lifetime.retire(pending) }
}
