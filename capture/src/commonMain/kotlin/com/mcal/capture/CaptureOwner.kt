@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.mcal.capture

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

private class CaptureOwnerCall(val owner: CaptureOwner) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CaptureOwnerCall>
}

/** SDK window context for camera bindings. The provider/lifecycle are borrowed and exclusive
 * to this device owner; applications consume sessions, never implement a platform adapter.
 * Device callbacks cannot re-enter their owner. Close cancels/joins pending bindings before
 * releasing the provider. A session is owned until this owner or its lifecycle is destroyed.
 */
public class CaptureOwner(
    parent: CoroutineScope, private val lifecycle: Lifecycle, private val provider: CaptureProvider,
) : AbstractCoroutineContextElement(Key), AsyncCloseable {
    public companion object Key : CoroutineContext.Key<CaptureOwner>
    private val lock = SynchronizedObject()
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]) + this + CaptureOwnerCall(this))
    private val pending = mutableListOf<Deferred<CaptureSession>>()
    private var completion: CompletableDeferred<Unit>? = null
    private val watcher = atomic<Job?>(null)
    init {
        requireNotNull(parent.coroutineContext[Job]) { "Capture needs an owning Job" }
        val created = parent.launch(start = CoroutineStart.ATOMIC) {
            try { lifecycle.state.first { it == LifecycleState.Destroyed } }
            finally { withContext(NonCancellable) { runCatching { closeAndJoin() } } }
        }
        watcher.value = created
        if (!scope.isActive) created.cancel()
    }
    public val capabilities: CaptureCapabilities get() = provider.capabilities
    private fun alive() {
        if (completion != null || !scope.isActive || lifecycle.state.value == LifecycleState.Destroyed)
            throw CaptureException(CaptureErrorCode.Inactive, "Capture owner is closed")
    }
    private suspend fun checkReentry() {
        if (currentCoroutineContext()[CaptureOwnerCall]?.owner === this)
            throw CaptureException(CaptureErrorCode.Configuration, "Capture device callbacks cannot re-enter their owner")
    }
    public suspend fun bind(configuration: CaptureConfiguration): CaptureSession {
        checkReentry()
        currentCoroutineContext().ensureActive()
        val result = atomic<CaptureSession?>(null)
        val task = synchronized(lock) {
            alive()
            if (pending.size >= 16) throw CaptureException(CaptureErrorCode.Configuration, "Too many pending capture bindings")
            scope.async(start = CoroutineStart.LAZY) {
                provider.bindToLifecycle(scope, lifecycle, configuration).also { result.value = it }
            }.also { pending += it }
        }
        try {
            task.start(); val session = task.await()
            currentCoroutineContext().ensureActive(); synchronized(lock) { alive() }
            result.value = null; return session
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                task.cancel(); task.join()
                try { result.getAndSet(null)?.shutdown() } catch (close: Throwable) { if (error !== close) error.addSuppressed(close) }
            }
            throw error
        } finally { synchronized(lock) { pending.removeAll { it === task } } }
    }
    override suspend fun closeAndJoin() {
        checkReentry()
        withContext(NonCancellable) {
            var first = false
            val done = synchronized(lock) { completion ?: CompletableDeferred<Unit>().also { completion = it; first = true } }
            if (first) {
                var failure: Throwable? = null
                suspend fun release(block: suspend () -> Unit) {
                    try { block() } catch (error: Throwable) { if (failure == null) failure = error else if (error !== failure) failure!!.addSuppressed(error) }
                }
                scope.cancel(); release { scope.coroutineContext[Job]?.join() }
                release { provider.unbindAll() }
                synchronized(lock) { pending.clear() }
                watcher.value?.cancel()
                failure?.let { done.completeExceptionally(it) } ?: done.complete(Unit)
            }
            done.await()
        }
    }
}
