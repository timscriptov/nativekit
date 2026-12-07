package com.mcal.lifecycle
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.runTest

class LifecycleObservationTest {
    @Test fun rapidTransitionsAreNotConflatedAndClosingRemovesTheObserver() {
        val lifecycle=Lifecycle();val seen=mutableListOf<LifecycleState>()
        val subscription=lifecycle.observe { seen+=it }
        lifecycle.moveTo(LifecycleState.Resumed);lifecycle.moveTo(LifecycleState.Started);lifecycle.moveTo(LifecycleState.Resumed)
        assertEquals(listOf(LifecycleState.Initialized,LifecycleState.Resumed,LifecycleState.Started,LifecycleState.Resumed),seen)
        subscription.close();subscription.close();lifecycle.moveTo(LifecycleState.Destroyed)
        assertEquals(4,seen.size);assertEquals(LifecycleState.Destroyed,lifecycle.state.value)
    }
    @Test fun reentrantChangesPreserveOrderForEveryObserver() {
        val lifecycle=Lifecycle();val seen=mutableListOf<LifecycleState>()
        lifecycle.observe { if(it==LifecycleState.Started)lifecycle.moveTo(LifecycleState.Resumed) }
        lifecycle.observe { seen+=it }
        lifecycle.moveTo(LifecycleState.Started)
        assertEquals(listOf(LifecycleState.Initialized,LifecycleState.Started,LifecycleState.Resumed),seen)
    }
    @Test fun unconfinedFlowReentryDoesNotReverseSynchronousEvents()=runTest {
        val lifecycle=Lifecycle();val seen=mutableListOf<LifecycleState>()
        lifecycle.observe { seen+=it }
        val collector=launch(Dispatchers.Unconfined) { lifecycle.state.collect { if(it==LifecycleState.Started)lifecycle.moveTo(LifecycleState.Resumed) } }
        lifecycle.moveTo(LifecycleState.Started);collector.cancelAndJoin()
        assertEquals(listOf(LifecycleState.Initialized,LifecycleState.Started,LifecycleState.Resumed),seen)
    }
    @Test fun failingObserversDoNotSkipResourceCleanupOrBreakFutureTransitions() {
        val lifecycle=Lifecycle();var releases=0
        val failing=lifecycle.observe { if(it==LifecycleState.Created)error("observer failed") }
        lifecycle.observe { if(it==LifecycleState.Created)releases++ }
        assertFailsWith<IllegalStateException>{lifecycle.moveTo(LifecycleState.Created)}
        assertEquals(1,releases);failing.close()
        lifecycle.moveTo(LifecycleState.Destroyed)
        assertFailsWith<IllegalStateException>{lifecycle.moveTo(LifecycleState.Resumed)}
    }
}
