package com.mcal.capture.apple

import kotlin.test.*

class AppleCaptureClockTest {
    @Test fun audioAndVideoKeepTheirOffsetAcrossOneSharedPauseTimeline() {
        val clock=AppleCaptureClock()
        clock.beginSegment(1_000_000_000)
        assertEquals(0L,clock.timestamp(1_000_000_000))
        clock.accepted(0,20_000_000)
        clock.accepted(10_000_000,33_000_000)
        assertEquals(43_000_000L,clock.durationNanos)
        clock.pause(true);assertNull(clock.timestamp(1_500_000_000));assertEquals(43_000_000L,clock.durationNanos)
        clock.pause(false);clock.beginSegment(2_000_000_000)
        assertEquals(43_000_000L,clock.timestamp(2_000_000_000))
        assertEquals(53_000_000L,clock.timestamp(2_010_000_000))
        clock.accepted(43_000_000,20_000_000);clock.accepted(53_000_000,33_000_000)
        assertEquals(86_000_000L,clock.durationNanos)
    }
    @Test fun pauseBeforeFirstSampleAndRepeatedPauseCallsDoNotInventDuration() {
        val clock=AppleCaptureClock();clock.pause(true);clock.pause(true)
        assertNull(clock.timestamp(10_000));clock.pause(false);clock.pause(false)
        clock.beginSegment(50_000);assertEquals(0L,clock.timestamp(50_000))
        clock.accepted(0,10_000);clock.pause(true);clock.pause(false);clock.beginSegment(80_000)
        assertEquals(10_000L,clock.timestamp(80_000));assertEquals(10_000L,clock.durationNanos)
    }
    @Test fun longWaveformsRemainBoundedAndPreserveOlderPeaks() {
        val waveform=CaptureWaveform()
        waveform.add(0,100)
        repeat(10_000){waveform.add(it*50_000_000L,if(it==9_999)80 else 1)}
        val values=waveform.snapshot();assertTrue(values.size<=1024);assertEquals(100,values.first());assertTrue(values.any{it==80})
    }
}
