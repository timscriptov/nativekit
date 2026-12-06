package com.mcal.runtime

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class ResourceOwnerTest {
    @Test fun nestedResourcesCloseInReverseOrderAndAliasesDoNotCloseTwice() = runTest {
        val order = mutableListOf<Int>()
        val parent = ResourceOwner(); val child = ResourceOwner()
        val first = object : AsyncCloseable { override suspend fun closeAndJoin() { order += 1 } }
        parent.own(first); parent.own(first); parent.own(child)
        child.own(object : AsyncCloseable { override suspend fun closeAndJoin() { order += 2 } })
        parent.closeAndJoin(); parent.closeAndJoin()
        assertEquals(listOf(2, 1), order)
        assertFailsWith<IllegalArgumentException> { ResourceOwner().let { it.own(it) } }
    }
    @Test fun concurrentAndCancelledCallersAwaitTheSameCompleteTeardown() = runTest {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val owner = ResourceOwner(); val original = IllegalStateException("first release")
        val other = IllegalArgumentException("second release")
        var closed = 0
        owner.own(object : AsyncCloseable { override suspend fun closeAndJoin() { closed++; throw other } })
        owner.own(object : AsyncCloseable {
            override suspend fun closeAndJoin() { entered.complete(Unit); release.await(); closed++; throw original }
        })
        val a = async { runCatching { owner.closeAndJoin() }.exceptionOrNull() }
        entered.await()
        val b = async { runCatching { owner.closeAndJoin() }.exceptionOrNull() }
        yield(); assertFalse(b.isCompleted)
        release.complete(Unit)
        assertSame(original, a.await()); assertSame(original, b.await())
        assertEquals(2, closed); assertEquals(listOf(other), original.suppressedExceptions)
        var waited = false
        val closing = CompletableDeferred<Unit>(); val finish = CompletableDeferred<Unit>()
        val c = ResourceOwner()
        c.own(object : AsyncCloseable { override suspend fun closeAndJoin() { closing.complete(Unit); finish.await(); waited = true } })
        val cancelled = launch { c.closeAndJoin() }
        closing.await(); cancelled.cancel(); assertFalse(cancelled.isCompleted)
        finish.complete(Unit); cancelled.join()
        assertTrue(waited)
    }
    @Test fun registrationAfterCloseReleasesTheRejectedResourceBeforeThrowing() = runTest {
        val owner = ResourceOwner(); owner.closeAndJoin()
        var closed = false
        val resource = object : AsyncCloseable { override suspend fun closeAndJoin() { yield(); closed = true } }
        assertFailsWith<IllegalStateException> { owner.own(resource) }
        assertTrue(closed)
    }
}
