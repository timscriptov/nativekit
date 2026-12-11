package com.mcal.paging

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class PagerTest {
    @Test fun coalescesRequestsDeduplicatesItemsAndEvictsOppositePages() = runTest {
        val gate = CompletableDeferred<Unit>(); val calls = mutableListOf<Int>()
        val pager = Pager(this, PageSource<Int, Int> { key, _ ->
            calls += key
            if (key == 1) gate.await()
            when (key) {
                0 -> Page(listOf(1, 2), next = 1)
                1 -> Page(listOf(2, 3), previous = 0, next = 2)
                else -> Page(listOf(4), previous = 1)
            }
        }, 0, { it }, maximumPages = 2, maximumItems = 4)
        pager.refresh()
        val first = async { pager.append() }; val second = async { pager.append() }
        runCurrent(); assertEquals(listOf(0, 1), calls)
        gate.complete(Unit); first.await(); second.await()
        assertEquals(listOf(1, 2, 3), pager.state.value.items)
        pager.append()
        assertEquals(listOf(2, 3, 4), pager.state.value.items)
        assertTrue(pager.state.value.canPrepend)
        pager.closeAndJoin(); assertTrue(pager.state.value.closed)
    }
    @Test fun refreshInvalidationRejectsLateOldGenerationResults() = runTest {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); var calls = 0
        val pager = Pager(this, PageSource<Int, Int> { _, _ ->
            calls++
            if (calls == 1) { entered.complete(Unit); withContext(NonCancellable) { release.await() }; Page(listOf(1)) }
            else Page(listOf(2))
        }, 0, { it })
        val old = async { runCatching { pager.refresh() } }; entered.await()
        val fresh = async { pager.invalidate() }; runCurrent()
        release.complete(Unit); old.await(); fresh.await()
        assertEquals(listOf(2), pager.state.value.items)
        assertEquals(2, calls); assertEquals(2L, pager.state.value.generation)
        pager.closeAndJoin()
    }
    @Test fun sourceFailuresCanRetryWithoutInventingAnEndOfList() = runTest {
        var fail = true
        val pager = Pager(this, PageSource<Int, Int> { key, _ ->
            if (key == 1 && fail) { fail = false; error("offline") }
            if (key == 0) Page(listOf(1), next = 1) else Page(listOf(2))
        }, 0, { it })
        pager.refresh(); pager.append()
        assertIs<PageLoadState.Failed>(pager.state.value.append); assertTrue(pager.state.value.canAppend)
        pager.retry(PageDirection.Append)
        assertEquals(listOf(1, 2), pager.state.value.items)
        assertFalse(pager.state.value.canAppend)
        pager.closeAndJoin()
    }
}
