package com.mcal.audio
import kotlinx.cinterop.toKString
import kotlinx.coroutines.*
import platform.posix.getenv
import kotlin.test.Test

class NativeAudioTest {
    private val checks get() = AudioConformance(
        checkNotNull(getenv("NATIVEKIT_AUDIO_TEST_OUTPUT")?.toKString()),
        checkNotNull(getenv("NATIVEKIT_AUDIO_TEST_INPUT")?.toKString()),
    )
    @Test fun outputAndDevices()=runBlocking{checks.outputAndDevices()}
    @Test fun deviceProcessedPlaybackClock()=runBlocking{checks.deviceProcessedPlaybackClock()}
    @Test fun playbackQueriesRaceRuntimeClose()=runBlocking{checks.playbackQueriesRaceRuntimeClose()}
    @Test fun ownedEffectsFlushThroughTheBackend()=runBlocking{checks.ownedEffectsFlushThroughTheBackend()}
    @Test fun mixedSourcesConvertAndDrainThroughTheBackend()=runBlocking{checks.mixedSourcesConvertAndDrainThroughTheBackend()}
    @Test fun openingMixerAndParentCloseRace()=runBlocking{checks.openingMixerAndParentCloseRace()}
    @Test fun ownerDestructionJoinsMixerAndBlockedProducer()=runBlocking{checks.ownerDestructionJoinsMixerAndBlockedProducer()}
    @Test fun inputFramesOverflowAndSignal()=runBlocking{checks.inputFramesOverflowAndSignal()}
    @Test fun limitsAndValidation()=runBlocking{checks.limitsAndValidation()}
    @Test fun producerCancellationAndConcurrentClose()=runBlocking{checks.producerCancellationAndConcurrentClose()}
    @Test fun openingAndParentCloseRace()=runBlocking{checks.openingAndParentCloseRace()}
    @Test fun runtimeQueriesRaceClose()=runBlocking{checks.runtimeQueriesRaceClose()}
    @Test fun ownerClosesInputsAcrossARapidStopResume()=runBlocking{checks.ownerClosesInputsAcrossARapidStopResume()}
    @Test fun backgroundCancelsPendingPermissionWithoutRestartingInput()=runBlocking{checks.backgroundCancelsPendingPermissionWithoutRestartingInput()}
    @Test fun parentCancellationClosesInheritedAudioOwner()=runBlocking{checks.parentCancellationClosesInheritedAudioOwner()}
    @Test fun windowDestructionJoinsPendingRuntimeCreation()=runBlocking{checks.windowDestructionJoinsPendingRuntimeCreation()}
    @Test fun runtimeCloseCancelsItsPendingPermission()=runBlocking{checks.runtimeCloseCancelsItsPendingPermission()}
    @Test fun runtimePreparationIsLazyAndFailureDoesNotCloseWindow()=runBlocking{checks.runtimePreparationIsLazyAndFailureDoesNotCloseWindow()}
}
