package com.mcal.ui.runtime

import com.mcal.lifecycle.Lifecycle
import com.mcal.runtime.AsyncCloseable
import com.mcal.lifecycle.LifecycleState
import com.mcal.savedstate.SavedStateRegistry
import kotlinx.coroutines.*
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext

/**
 * One scene's lifecycle and effect scope. The host supplies its UI dispatcher and serializes
 * lifecycle, composition and state access there. The lifecycle and saved-state registry are
 * borrowed: closing this owner never destroys them. Use a distinct savedStateKey per scene.
 */
public class UiCompositionOwner(
    public val lifecycle: Lifecycle,
    coroutineContext: CoroutineContext,
    public val savedStateRegistry: SavedStateRegistry? = null,
    public val savedStateKey: String = "ui",
) : AutoCloseable, AsyncCloseable {
    init {
        require(coroutineContext[ContinuationInterceptor] != null) { "A host UI dispatcher is required" }
        require(savedStateKey.isNotBlank())
    }
    private val job = SupervisorJob(coroutineContext[Job])
    private val scope = CoroutineScope(coroutineContext + job)
    internal val cleanupContext: CoroutineContext get() = scope.coroutineContext.minusKey(Job)
    private var detachScene: (() -> Unit)? = null
    private var closed = false
    private val lastEffectJobs = LinkedHashMap<String, Job>()
    public val isClosed: Boolean get() = closed

    internal fun attach(closeScene: () -> Unit) {
        check(!closed) { "Composition owner is closed" }
        check(detachScene == null) { "Composition owner already has a scene" }
        detachScene = closeScene
    }

    internal fun launchEffect(key: String, minimum: LifecycleState, block: suspend CoroutineScope.() -> Unit): AutoCloseable {
        check(!closed) { "Composition owner is closed" }
        require(minimum in setOf(LifecycleState.Created, LifecycleState.Started, LifecycleState.Resumed))
        var running: Job? = null
        var active = false
        val observation = lifecycle.observe { state ->
            val next = state.isAtLeast(minimum)
            if (next != active) {
                active = next
                val previous = running ?: lastEffectJobs[key]
                previous?.cancel()
                if (next) {
                    running = scope.launch {
                        previous?.join()
                        ensureActive()
                        block()
                    }
                    lastEffectJobs[key] = running!!
                }
            }
        }
        return AutoCloseable { observation.close(); running?.cancel(); Unit }
    }

    /** Detaches callbacks immediately; [closeAndJoin] also waits for effect finalizers. */
    override fun close() {
        if (closed) return
        closed = true
        job.cancel()
        lastEffectJobs.clear()
        val detach = detachScene
        detachScene = null
        detach?.invoke()
    }

    override suspend fun closeAndJoin() = withContext(NonCancellable) {
        try { close() } finally { job.join() }
    }
}
