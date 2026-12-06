package com.mcal.viewmodel

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ViewModelTest {
    @Test fun clearReturnsImmediatelyAndAwaitIncludesOwnerAndResourceCleanup()=runTest{
        val started=CompletableDeferred<Unit>();val stopping=CompletableDeferred<Unit>()
        val releaseOwner=CompletableDeferred<Unit>();val cleanup=CompletableDeferred<Unit>();val releaseCleanup=CompletableDeferred<Unit>()
        var clearing=0;var released=0
        val model=object:ViewModel(StandardTestDispatcher(testScheduler)){
            override fun onClearing(){clearing++}
            override suspend fun onCleared(){cleanup.complete(Unit);releaseCleanup.await();released++}
        }
        model.viewModelScope.launch{
            try{started.complete(Unit);awaitCancellation()}
            finally{withContext(NonCancellable){stopping.complete(Unit);releaseOwner.await()}}
        }
        try{
            withTimeout(5000){started.await()};model.clear()
            assertEquals(1,clearing);assertTrue(model.isCleared);assertFalse(model.viewModelScope.isActive)
            withTimeout(5000){stopping.await()};assertFalse(cleanup.isCompleted)
            releaseOwner.complete(Unit);withTimeout(5000){cleanup.await()}
            val waiting=async(start=CoroutineStart.UNDISPATCHED){model.awaitCleared()}
            assertTrue(waiting.isActive);assertEquals(0,released)
            releaseCleanup.complete(Unit);withTimeout(5000){waiting.await()}
            repeat(3){model.clear();model.awaitCleared()}
            assertEquals(1,clearing);assertEquals(1,released)
        }finally{releaseOwner.complete(Unit);releaseCleanup.complete(Unit);withTimeout(5000){model.awaitCleared()}}
    }

    @Test fun cleanupStillRunsAfterAnImmediateHookFailsAndBothFailuresReachTheWaiter()=runTest{
        var released=0
        val first=IllegalStateException("Immediate cleanup failed")
        val second=IllegalArgumentException("Resource cleanup failed")
        val model=object:ViewModel(StandardTestDispatcher(testScheduler)){
            override fun onClearing(){throw first}
            override suspend fun onCleared(){released++;throw second}
        }
        model.clear()
        val failure=withTimeout(5000){assertFailsWith<IllegalStateException>{model.awaitCleared()}}
        assertSame(first,failure);assertEquals(listOf(second),failure.suppressedExceptions)
        assertEquals(1,released);assertFalse(model.viewModelScope.isActive)
        assertSame(first,assertFailsWith<IllegalStateException>{model.awaitCleared()})
        assertEquals(1,released)
    }
}
