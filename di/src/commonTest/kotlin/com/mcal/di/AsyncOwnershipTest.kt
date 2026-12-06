package com.mcal.di

import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class AsyncOwnershipTest {
    private class Resource(val events: MutableList<String>, val name: String, val gate: CompletableDeferred<Unit>? = null, val fail: Boolean = false) : SuspendCloseable {
        override fun close() { error("Asynchronous ownership must await cleanup") }
        override suspend fun closeAndJoin() {
            events += "$name:start"
            gate?.await()
            events += "$name:end"
            if (fail) error(name)
        }
    }

    @Test fun descendantsFinishBeforeDependenciesAndConcurrentClosersJoinTheSameTeardown() = runTest {
        val events = mutableListOf<String>(); val gate = CompletableDeferred<Unit>()
        val container = startNativeContainer()
        container.root.declare(Resource(events,"root"))
        val child = container.createScope("child")
        val resource = Resource(events,"child",gate)
        child.declare(resource)
        child.declare<SuspendCloseable>(resource)
        assertFailsWith<IllegalStateException> { container.close() }
        assertFalse(container.root.isClosed)
        val first = launch { container.closeAndJoin() }
        runCurrent()
        assertEquals(listOf("child:start"), events)
        val second = launch { container.closeAndJoin() }
        runCurrent()
        assertFalse(first.isCompleted); assertFalse(second.isCompleted)
        assertFailsWith<IllegalStateException> { container.createScope("late") }
        gate.complete(Unit); advanceUntilIdle()
        first.join(); second.join()
        assertEquals(listOf("child:start","child:end","root:start","root:end"),events)
    }

    @Test fun cancellationAndOneFailureStillReleaseEveryOwner() = runTest {
        val events = mutableListOf<String>(); val gate = CompletableDeferred<Unit>()
        val container = startNativeContainer()
        container.root.declare(Resource(events,"root",fail=true))
        container.createScope("child").declare(Resource(events,"child",gate,fail=true))
        val closer = launch { runCatching { container.closeAndJoin() } }
        runCurrent(); closer.cancel(); gate.complete(Unit); advanceUntilIdle()
        assertEquals(listOf("child:start","child:end","root:start","root:end"),events)
        val failure = runCatching { container.closeAndJoin() }.exceptionOrNull()!!
        assertEquals("child",failure.message)
        assertEquals("root",failure.suppressedExceptions.single().message)
    }
}
