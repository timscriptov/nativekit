package com.mcal.lifecycle

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class LifecycleTest {
    @Test fun visibilityRestartsWorkAfterPreviousCleanupAndDestructionCancelsChildren() = runTest {
        val lifecycle = Lifecycle()
        val events = mutableListOf<String>()
        val observer = launch {
            lifecycle.repeatOnResumed {
                events += "start"
                try { awaitCancellation() } finally { withContext(NonCancellable) { delay(10); events += "stop" } }
            }
        }
        runCurrent(); assertTrue(events.isEmpty())
        lifecycle.moveTo(LifecycleState.Resumed); runCurrent()
        lifecycle.moveTo(LifecycleState.Started); runCurrent()
        lifecycle.moveTo(LifecycleState.Resumed); advanceUntilIdle()
        assertEquals(listOf("start", "stop", "start"), events)
        lifecycle.moveTo(LifecycleState.Destroyed); advanceUntilIdle()
        assertEquals(listOf("start", "stop", "start", "stop"), events)
        assertTrue(observer.isCompleted)
        assertFailsWith<IllegalStateException> { lifecycle.moveTo(LifecycleState.Resumed) }
    }

    @Test fun startedWorkSurvivesResumeWithoutDuplicateSubscription() = runTest {
        val lifecycle = Lifecycle(); var starts = 0
        val observer = launch { lifecycle.repeatOn { starts++; awaitCancellation() } }
        lifecycle.moveTo(LifecycleState.Started); runCurrent()
        lifecycle.moveTo(LifecycleState.Resumed); runCurrent()
        lifecycle.moveTo(LifecycleState.Started); runCurrent()
        assertEquals(1, starts)
        lifecycle.moveTo(LifecycleState.Destroyed); advanceUntilIdle(); observer.join()
    }
}
