package com.mcal.media
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

class BrowserMediaPlayerTest {
    private val checks get()=MediaPlayerConformance(null)
    @Test fun mediaOwnerInheritsWindowAudioOutsideTheWindowScope()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.mediaOwnerInheritsWindowAudioOutsideTheWindowScope()}}
    @Test fun defaultPlayerConvertsAndDrainsEffects()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.defaultPlayerConvertsAndDrainsEffects()}}
    @Test fun pausedSeekPreservesIntentAndStartsAtTheRequestedFrame()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.pausedSeekPreservesIntentAndStartsAtTheRequestedFrame()}}
    @Test fun parentCloseJoinsASourceBlockedDuringSeek()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.parentCloseJoinsASourceBlockedDuringSeek()}}
    @Test fun windowAudioOwnerLossStopsSourceReads()=runTest(timeout=30.seconds){withContext(Dispatchers.Default){checks.windowAudioOwnerLossStopsSourceReads()}}
}
