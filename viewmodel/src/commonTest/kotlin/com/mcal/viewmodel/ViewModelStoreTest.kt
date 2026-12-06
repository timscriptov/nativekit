package com.mcal.viewmodel

import kotlinx.coroutines.*
import kotlin.test.*

class ViewModelStoreTest {
    private class First : ViewModel()
    private class Second : ViewModel()
    @Test fun keyTypeCannotChangeAndClearingWaitsForResourceOwners() = runBlocking<Unit> {
        val store = ViewModelStore()
        val first = store.getOrCreate("screen") { First() }
        assertSame(first, store.getOrCreate("screen") { First() })
        assertFailsWith<IllegalArgumentException> { store.getOrCreate("screen") { Second() } }
        store.clearAndJoin()
        assertTrue(first.isCleared)
        assertFailsWith<IllegalStateException> { store.getOrCreate("screen") { First() } }
    }
}
