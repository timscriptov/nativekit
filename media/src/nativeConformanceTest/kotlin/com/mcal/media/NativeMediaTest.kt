package com.mcal.media
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

class NativeMediaTest {
    @Test fun lifecycleAndParentCancellationJoinPendingOpenAndSeek()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){MediaOwnerConformance.lifecycleAndParentCancellationJoinPendingOpenAndSeek()}}
    @Test fun realSourceCallbacksRejectSiblingAndOwnerReentry()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){MediaOwnerConformance.realSourceCallbacksRejectSiblingAndOwnerReentry()}}
    @Test fun ioBudgetDoesNotPrefetchOutsideTheRequestedRange()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){MediaConformance.ioBudgetDoesNotPrefetchOutsideTheRequestedRange()}}
    @Test fun streamingSeekAndEof()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){MediaConformance.streamingSeekAndEof()}}
    @Test fun asynchronousShortReadsAndBorrowedInput()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){MediaConformance.asynchronousShortReadsAndBorrowedInput()}}
    @Test fun cancelledReadAndParentCloseJoinCallbacks()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){MediaConformance.cancelledReadAndParentCloseJoinCallbacks()}}
    @Test fun failureAndSourceCallbackReentry()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){MediaConformance.failureAndSourceCallbackReentry()}}
    @Test fun limitsAndInvalidInput()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){MediaConformance.limitsAndInvalidInput()}}
}
