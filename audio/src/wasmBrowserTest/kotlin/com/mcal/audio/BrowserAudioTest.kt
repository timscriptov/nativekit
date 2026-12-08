package com.mcal.audio
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

class BrowserAudioTest {
    private val checks get()=AudioConformance(null,null)
    @Test fun outputAndDevices()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.outputAndDevices()}}
    @Test fun deviceProcessedPlaybackClock()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.deviceProcessedPlaybackClock()}}
    @Test fun playbackQueriesRaceRuntimeClose()=runTest(timeout=40.seconds){withContext(Dispatchers.Default){checks.playbackQueriesRaceRuntimeClose()}}
    @Test fun ownedEffectsFlushThroughTheBackend()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.ownedEffectsFlushThroughTheBackend()}}
    @Test fun mixedSourcesConvertAndDrainThroughTheBackend()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.mixedSourcesConvertAndDrainThroughTheBackend()}}
    @Test fun openingMixerAndParentCloseRace()=runTest(timeout=40.seconds){withContext(Dispatchers.Default){checks.openingMixerAndParentCloseRace()}}
    @Test fun ownerDestructionJoinsMixerAndBlockedProducer()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.ownerDestructionJoinsMixerAndBlockedProducer()}}
    @Test fun inputFramesOverflowAndSignal()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.inputFramesOverflowAndSignal()}}
    @Test fun limitsAndValidation()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.limitsAndValidation()}}
    @Test fun producerCancellationAndConcurrentClose()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.producerCancellationAndConcurrentClose()}}
    @Test fun openingAndParentCloseRace()=runTest(timeout=40.seconds){withContext(Dispatchers.Default){checks.openingAndParentCloseRace()}}
    @Test fun runtimeQueriesRaceClose()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.runtimeQueriesRaceClose()}}
    @Test fun ownerClosesInputsAcrossARapidStopResume()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.ownerClosesInputsAcrossARapidStopResume()}}
    @Test fun backgroundCancelsPendingPermissionWithoutRestartingInput()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.backgroundCancelsPendingPermissionWithoutRestartingInput()}}
    @Test fun parentCancellationClosesInheritedAudioOwner()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.parentCancellationClosesInheritedAudioOwner()}}
    @Test fun windowDestructionJoinsPendingRuntimeCreation()=runTest(timeout=40.seconds){withContext(Dispatchers.Default){checks.windowDestructionJoinsPendingRuntimeCreation()}}
    @Test fun runtimeCloseCancelsItsPendingPermission()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.runtimeCloseCancelsItsPendingPermission()}}
    @Test fun runtimePreparationIsLazyAndFailureDoesNotCloseWindow()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.runtimePreparationIsLazyAndFailureDoesNotCloseWindow()}}
}
