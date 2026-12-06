package com.mcal.navigation

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.takeWhile

public class ScreenLifecycle {
    private val mutableState = MutableStateFlow(ScreenLifecycleState.Initialized)
    public val state: StateFlow<ScreenLifecycleState> = mutableState.asStateFlow()

    /** Host-only transition. Destroyed lifecycles cannot be reused. */
    public fun moveTo(value: ScreenLifecycleState): Unit {
        check(
            state.value != ScreenLifecycleState.Destroyed ||
                value == ScreenLifecycleState.Destroyed,
        )
        mutableState.value = value
    }

    /** Structured work that stops while covered/backgrounded and restarts when active again. */
    public suspend fun repeatOnResumed(block: suspend CoroutineScope.() -> Unit): Unit =
        coroutineScope {
            state
                .takeWhile { it != ScreenLifecycleState.Destroyed }
                .collectLatest { value ->
                    if (value == ScreenLifecycleState.Resumed) coroutineScope { block() }
                }
        }
}
