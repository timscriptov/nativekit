@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class, kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.desktop

import kotlinx.coroutines.*
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.AtomicInt
import kotlin.coroutines.CoroutineContext

/** Resumptions return to the window/GPU owner, including cancellation finalizers. */
internal class DesktopUiDispatcher(private val wake: () -> Unit, private val failed: (Throwable) -> Unit) : CoroutineDispatcher(), AutoCloseable {
    private val thread = desktopThreadId()
    private data class Queue(val pending: List<Runnable> = emptyList(), val closed: Boolean = false)
    private val queue = AtomicReference(Queue())
    private val waking = AtomicInt(0)
    override fun isDispatchNeeded(context: CoroutineContext): Boolean = desktopThreadId() != thread
    override fun dispatch(context: CoroutineContext, block: Runnable) {
        waking.fetchAndAdd(1)
        try {
        while (true) {
            val old = queue.load()
            if (old.closed) {
                context[Job]?.cancel(CancellationException("Desktop window dispatcher is closed"))
                Dispatchers.Default.dispatch(context, block)
                return
            }
            if (queue.compareAndSet(old, Queue(old.pending + block))) break
        }
        wake()
        } finally { waking.fetchAndAdd(-1) }
    }
    fun drain(): Boolean {
        check(desktopThreadId() == thread)
        var work: List<Runnable>
        while (true) {
            val old = queue.load(); work = old.pending
            if (work.isEmpty()) return false
            if (queue.compareAndSet(old, old.copy(pending = emptyList()))) break
        }
        work.forEach { try { it.run() } catch (error: Throwable) { failed(error) } }
        return true
    }
    override fun close() {
        check(desktopThreadId() == thread)
        while (true) {
            val old = queue.load()
            check(old.pending.isEmpty()) { "Window dispatcher still owns pending work" }
            if (queue.compareAndSet(old, old.copy(closed = true))) break
        }
        // A worker may have enqueued its last continuation just before teardown.
        // Finish that worker's SDL_PushEvent before unloading SDL's function table.
        while (waking.load() != 0) desktopSleep(1u)
    }
}
