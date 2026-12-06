package com.mcal.viewmodel

import com.mcal.di.*
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ScopeOwnershipTest {
    private class Dependency(private val events: MutableList<String>) : AutoCloseable {
        var closed = false
        override fun close() { closed = true; events += "dependency" }
    }
    @Test fun anAccountAwaitsModelJobsAndNativeCleanupBeforeClosingTheirDependency() = runTest {
        val events = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        val dependency = Dependency(events)
        val model = object : ViewModel(StandardTestDispatcher(testScheduler)) {
            override suspend fun onCleared() {
                assertFalse(dependency.closed)
                events += "model"
            }
        }
        model.viewModelScope.launch {
            try { awaitCancellation() } finally { withContext(NonCancellable) {
                events += "job:stopping"
                gate.await()
                assertFalse(dependency.closed)
                events += "job:stopped"
            } }
        }
        val container = startNativeContainer()
        val account = container.createScope("account")
        account.declare(dependency)
        account.declare<ViewModel>(model)
        runCurrent()
        val closer = launch { container.closeAndJoin() }
        runCurrent()
        assertEquals(listOf("job:stopping"),events)
        assertFalse(closer.isCompleted)
        gate.complete(Unit); advanceUntilIdle(); closer.join()
        assertEquals(listOf("job:stopping","job:stopped","model","dependency"),events)
    }
}
