package com.mcal.lifecycle

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.*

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

    public fun moveTo(value: LifecycleState) {
        check(state.value != LifecycleState.Destroyed || value == LifecycleState.Destroyed) { "Lifecycle is destroyed" }
        check(value != LifecycleState.Initialized || state.value == LifecycleState.Initialized) { "An active lifecycle cannot become uninitialized" }
        mutable.value = value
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
