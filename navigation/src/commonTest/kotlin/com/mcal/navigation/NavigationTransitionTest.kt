package com.mcal.navigation

import com.mcal.di.startNativeContainer
import com.mcal.lifecycle.LifecycleState
import com.mcal.runtime.AsyncCloseable
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class NavigationTransitionTest {
    private data class Route(val value: String) : NavKey

    @Test fun outgoingOwnersRemainStartedUntilTheirLastLeaseFinishes() = runTest {
        val container = startNativeContainer()
        val nav = Navigator(Route("root")); nav.push(Route("detail"))
        val host = NavigationHost(nav, container.root, "transition"); host.synchronize()
        val outgoing = host.entries.last()
        var released = 0
        outgoing.scope.declare<AutoCloseable>(AutoCloseable { released++ })
        val first = host.beginTransition(); val second = host.beginTransition()
        assertTrue(nav.pop()); host.synchronize()
        assertSame(outgoing, host.retainedEntries.single())
        assertEquals(LifecycleState.Started, outgoing.lifecycle.state.value)
        first.complete(); assertEquals(0, released)
        assertSame(outgoing, host.owner(outgoing.entry.id))
        second.complete(); second.complete()
        assertTrue(host.retainedEntries.isEmpty()); assertEquals(1, released)
        assertEquals(LifecycleState.Destroyed, outgoing.lifecycle.state.value)
        host.close(); container.close()
    }

    @Test fun predictiveCancelDoesNotPopAndCommitRetainsTheOutgoingOwner() = runTest {
        val container = startNativeContainer(); val nav = Navigator(Route("root")); nav.push(Route("detail"))
        val host = NavigationHost(nav, container.root, "predictive"); host.synchronize()
        val original = nav.state.value.backStack
        val back = assertNotNull(host.beginPredictiveBack())
        back.updateProgress(.65f); assertEquals(.65f, back.progress.value)
        assertEquals(LifecycleState.Started, host.entries.first().lifecycle.state.value)
        assertFailsWith<IllegalArgumentException> { back.updateProgress(Float.NaN) }
        back.cancel(); back.cancel()
        assertFalse(back.commit()); assertEquals(original, nav.state.value.backStack)
        assertEquals(LifecycleState.Created, host.entries.first().lifecycle.state.value)
        val committed = assertNotNull(host.beginPredictiveBack())
        assertTrue(committed.commit()); assertTrue(committed.commit())
        assertEquals(1, nav.state.value.backStack.size)
        assertEquals(committed.outgoingEntryId, host.retainedEntries.single().entry.id)
        committed.complete(); assertTrue(host.retainedEntries.isEmpty())
        host.close(); container.close()
    }

    @Test fun predictiveCommitRejectsAChangedStackAndHostCloseFinishesEveryLease() = runTest {
        val container = startNativeContainer(); val nav = Navigator(Route("root")); nav.push(Route("detail"))
        val host = NavigationHost(nav, container.root, "stale"); host.synchronize()
        val back = assertNotNull(host.beginPredictiveBack())
        nav.push(Route("new"))
        assertFalse(back.commit()); assertTrue(back.transition.isComplete)
        assertEquals(Route("new"), nav.state.value.current.route)
        assertFailsWith<IllegalArgumentException> { host.beginTransition(setOf(999)) }
        val transition = host.beginTransition()
        host.close(); assertTrue(transition.isComplete)
        transition.complete(); assertTrue(host.entries.isEmpty()); container.close()
    }

    @Test fun concurrentCompletionAndCancelledCallerStillAwaitResourceCleanup() = runTest {
        val container = startNativeContainer(); val nav = Navigator(Route("root")); nav.push(Route("detail"))
        val host = NavigationHost(nav, container.root, "await"); host.synchronize()
        val started = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        var releases = 0
        host.entries.last().scope.declare<AsyncCloseable>(object : AsyncCloseable {
            override suspend fun closeAndJoin() { releases++; started.complete(Unit); release.await() }
        })
        val transition = host.beginTransition(); nav.pop(); host.synchronize()
        val first = launch { transition.complete() }; started.await()
        val second = launch { transition.complete() }; runCurrent()
        first.cancel(); runCurrent()
        assertFalse(first.isCompleted); assertFalse(second.isCompleted)
        release.complete(Unit); first.join(); second.join()
        assertEquals(1, releases); assertTrue(host.retainedEntries.isEmpty())
        host.close(); container.close()
    }
}
