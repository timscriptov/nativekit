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
    @Test fun inputFramesOverflowAndSignal()=runBlocking{checks.inputFramesOverflowAndSignal()}
    @Test fun limitsAndValidation()=runBlocking{checks.limitsAndValidation()}
    @Test fun producerCancellationAndConcurrentClose()=runBlocking{checks.producerCancellationAndConcurrentClose()}
    @Test fun openingAndParentCloseRace()=runBlocking{checks.openingAndParentCloseRace()}
    @Test fun runtimeQueriesRaceClose()=runBlocking{checks.runtimeQueriesRaceClose()}
}
