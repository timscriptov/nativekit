@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.media
import kotlinx.cinterop.toKString
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import platform.posix.getenv
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

class NativeMediaPlayerTest {
    private val checks get()=MediaPlayerConformance(getenv("NATIVEKIT_AUDIO_TEST_OUTPUT")?.toKString())
    @Test fun mediaOwnerInheritsWindowAudioOutsideTheWindowScope()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.mediaOwnerInheritsWindowAudioOutsideTheWindowScope()}}
    @Test fun defaultPlayerConvertsAndDrainsEffects()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.defaultPlayerConvertsAndDrainsEffects()}}
    @Test fun pausedSeekPreservesIntentAndStartsAtTheRequestedFrame()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.pausedSeekPreservesIntentAndStartsAtTheRequestedFrame()}}
    @Test fun parentCloseJoinsASourceBlockedDuringSeek()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.parentCloseJoinsASourceBlockedDuringSeek()}}
    @Test fun windowAudioOwnerLossStopsSourceReads()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.windowAudioOwnerLossStopsSourceReads()}}
    @Test fun borrowedAudioDeliversPcmToLoopback()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.borrowedAudioDeliversPcmToLoopback(checkNotNull(getenv("NATIVEKIT_AUDIO_TEST_INPUT")?.toKString()))}}
}
