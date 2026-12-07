package com.mcal.lifecycle

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.*
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

public interface LifecycleObservation { public fun close() }

public enum class LifecycleState {
    Destroyed, Initialized, Created, Started, Resumed;

    public fun isAtLeast(minimum: LifecycleState): Boolean = this != Destroyed && ordinal >= minimum.ordinal
}

public interface LifecycleOwner {
    public val lifecycle: Lifecycle
}

/** Host-owned state. A destroyed owner is terminal; a new screen needs a new owner. */
public class Lifecycle(initial: LifecycleState = LifecycleState.Initialized) {
    private val mutable = MutableStateFlow(initial)
    public val state: StateFlow<LifecycleState> = mutable.asStateFlow()
    private val lock = SynchronizedObject()
    private class Observer(callback: (LifecycleState) -> Unit) { val callback = atomic<((LifecycleState) -> Unit)?>(callback) }
    private data class Event(val state: LifecycleState, val observers: List<Observer>)
    private val observers = mutableListOf<Observer>()
    private val events = ArrayDeque<Event>()
    private var dispatching = false

    public fun moveTo(value: LifecycleState) {
        val dispatch = synchronized(lock) {
            check(state.value != LifecycleState.Destroyed || value == LifecycleState.Destroyed) { "Lifecycle is destroyed" }
            check(value != LifecycleState.Initialized || state.value == LifecycleState.Initialized) { "An active lifecycle cannot become uninitialized" }
            if (state.value == value) return
            // Reserve event order before StateFlow resumes an unconfined collector,
            // which can reenter moveTo while the setter is still on the stack.
            val dispatch = enqueue(Event(value, observers.toList()))
            mutable.value = value
            dispatch
        }
        if (dispatch) dispatchEvents()
    }

    /** Observes every transition, including a stop/resume pair before a Flow collector runs.
     * Hosts serialize transitions on their UI dispatcher. Reentrant transitions keep event order.
     * Closing skips queued notifications; it does not interrupt an executing callback.
     */
    public fun observe(callback: (LifecycleState) -> Unit): LifecycleObservation {
        val entry = Observer(callback)
        val dispatch = synchronized(lock) { observers += entry; enqueue(Event(state.value, listOf(entry))) }
        try { if (dispatch) dispatchEvents() }
        catch (error: Throwable) { entry.callback.value = null; synchronized(lock) { observers.remove(entry) }; throw error }
        val unsubscribe = atomic<(() -> Unit)?>({ entry.callback.value = null; synchronized(lock) { observers.remove(entry) }; Unit })
        return object : LifecycleObservation { override fun close() { unsubscribe.getAndSet(null)?.invoke() } }
    }
    private fun enqueue(event: Event): Boolean {
        events.addLast(event)
        if (dispatching) return false
        dispatching = true
        return true
    }
    private fun dispatchEvents() {
        var failure: Throwable? = null
        while (true) {
            val event = synchronized(lock) { if (events.isEmpty()) { dispatching = false; null } else events.removeFirst() } ?: break
            for (entry in event.observers) {
                try { entry.callback.value?.invoke(event.state) }
                catch (error: Throwable) { if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error) }
            }
        }
        failure?.let { throw it }
    }

    /** Cancellation completes before the next active block starts. Child work belongs to this call. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    public suspend fun repeatOn(minimum: LifecycleState = LifecycleState.Started, block: suspend CoroutineScope.() -> Unit) {
        require(minimum in setOf(LifecycleState.Created, LifecycleState.Started, LifecycleState.Resumed))
        coroutineScope {
            state.transformWhile { emit(it); it != LifecycleState.Destroyed }
                .map { it.isAtLeast(minimum) }.distinctUntilChanged()
                .collectLatest { active -> if (active) coroutineScope { block() } }
        }
    }

    public suspend fun repeatOnResumed(block: suspend CoroutineScope.() -> Unit): Unit = repeatOn(LifecycleState.Resumed, block)
}

public fun <T> Flow<T>.whileActive(lifecycle: Lifecycle, minimum: LifecycleState = LifecycleState.Started): Flow<T> = channelFlow {
    lifecycle.repeatOn(minimum) { collect { send(it) } }
}
