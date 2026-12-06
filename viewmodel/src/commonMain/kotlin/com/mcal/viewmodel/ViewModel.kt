package com.mcal.viewmodel

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import com.mcal.di.SuspendCloseable
import kotlin.coroutines.CoroutineContext

/** An account or navigation entry owns a model. Clearing is terminal and idempotent. */
abstract class ViewModel(private val dispatcher: CoroutineContext = Dispatchers.Default.limitedParallelism(1)) : SuspendCloseable {
    private val job = SupervisorJob(dispatcher[Job])
    private val cleared = MutableStateFlow(false)
    private val released = CompletableDeferred<Unit>()
    val viewModelScope: CoroutineScope = CoroutineScope(dispatcher + job)
    val isCleared: Boolean get() = cleared.value

    fun clear() {
        if (!cleared.compareAndSet(false, true)) return
        job.cancel()
        val immediateFailure=runCatching{onClearing()}.exceptionOrNull()
        // Job.join() can return while invokeOnCompletion callbacks are still running.
        // Resource teardown has its own completion, outside the cancelled owner scope.
        CoroutineScope(dispatcher.minusKey(Job)+NonCancellable).launch {
            var failure=immediateFailure
            try{job.join();onCleared()}
            catch(e:Throwable){if(failure==null)failure=e else if(failure!==e)failure.addSuppressed(e)}
            if(failure==null)released.complete(Unit)else released.completeExceptionally(failure)
        }
    }
    suspend fun awaitCleared() { clear(); released.await() }
    protected fun closeResources(vararg resources: AutoCloseable?) {
        var failure: Throwable? = null
        resources.forEach { try { it?.close() } catch (e: Throwable) { if(failure==null)failure=e } }
        failure?.let { throw it }
    }
    /** Immediate state changes only; resource owners may still be returning from native APIs. */
    protected open fun onClearing() {}
    /** Runs after all owner coroutines have stopped; awaitCleared also waits for this hook. */
    protected open suspend fun onCleared() {}
    final override fun close() = clear()
    final override suspend fun closeAndJoin() = awaitCleared()
}
