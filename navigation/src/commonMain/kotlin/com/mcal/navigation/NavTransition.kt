package com.mcal.navigation

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** An owner retention lease. Rendering adapters must complete it when animation ends. */
public class NavTransition internal constructor(
    private val host: NavigationHost,
    internal val id: Long,
    public val entryIds: Set<Long>,
) {
    private val mutableProgress = MutableStateFlow(0f)
    public val progress: StateFlow<Float> = mutableProgress.asStateFlow()
    internal var completed = false
    public val isComplete: Boolean get() = completed

    public fun updateProgress(value: Float) {
        require(value.isFinite() && value in 0f..1f)
        if (!completed) mutableProgress.value = value
    }

    /** Idempotent. Concurrent callers wait for owner cleanup through the host lock. */
    public suspend fun complete(): Unit = host.completeTransition(this)
}

/** Preview does not mutate navigation; commit checks the entire original entry sequence. */
public class PredictiveBack internal constructor(
    private val host: NavigationHost,
    public val transition: NavTransition,
    internal val originalStack: List<Long>,
) {
    internal var committed: Boolean? = null
    public val outgoingEntryId: Long get() = originalStack.last()
    public val destinationEntryId: Long get() = originalStack[originalStack.lastIndex - 1]
    public val progress: StateFlow<Float> get() = transition.progress
    public fun updateProgress(value: Float): Unit = transition.updateProgress(value)

    /** A successful commit retains the outgoing owner until complete is awaited. */
    public suspend fun commit(): Boolean = host.commitPredictiveBack(this)
    /** Cancels an uncommitted preview, or finishes a previously committed animation. */
    public suspend fun cancel(): Unit = transition.complete()
    public suspend fun complete(): Unit = transition.complete()
}
