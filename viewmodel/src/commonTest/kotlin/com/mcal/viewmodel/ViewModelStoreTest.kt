package com.mcal.viewmodel

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

class ViewModelStoreTest {
    private class First(dispatcher: CoroutineDispatcher) : ViewModel(dispatcher)
    private class Second(dispatcher: CoroutineDispatcher) : ViewModel(dispatcher)
    @Test fun keyTypeCannotChangeAndClearingWaitsForResourceOwners() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = ViewModelStore()
        val first = store.getOrCreate("screen") { First(dispatcher) }
        assertSame(first, store.getOrCreate("screen") { First(dispatcher) })
        assertFailsWith<IllegalArgumentException> { store.getOrCreate("screen") { Second(dispatcher) } }
        store.clearAndJoin()
        assertTrue(first.isCleared)
        assertFailsWith<IllegalStateException> { store.getOrCreate("screen") { First(dispatcher) } }
    }
}
