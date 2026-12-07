package com.mcal.audio
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

class BrowserAudioTest {
    private val checks get()=AudioConformance(null,null)
    @Test fun outputAndDevices()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.outputAndDevices()}}
    @Test fun inputFramesOverflowAndSignal()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.inputFramesOverflowAndSignal()}}
    @Test fun limitsAndValidation()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.limitsAndValidation()}}
    @Test fun producerCancellationAndConcurrentClose()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.producerCancellationAndConcurrentClose()}}
    @Test fun openingAndParentCloseRace()=runTest(timeout=40.seconds){withContext(Dispatchers.Default){checks.openingAndParentCloseRace()}}
    @Test fun runtimeQueriesRaceClose()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.runtimeQueriesRaceClose()}}
}
