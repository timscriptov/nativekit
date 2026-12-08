package com.mcal.audio

import kotlin.math.*
import kotlin.test.*

class PcmEffectsTest {
    private val mono = PcmFormat(48000, 1)
    private val stereo = PcmFormat(48000, 2)

    @Test fun gainRampUsesFramesAndPreservesTheUnselectedSlice() {
        val gain = PcmGain(stereo)
        gain.setGainDb(20 * log10(.5), 4)
        val data = floatArrayOf(-7f, -7f, 1f, 1f, 1f, 1f, 1f, 1f, 1f, 1f, -9f, -9f)
        gain.process(data, 1, 4)
        assertContentEquals(floatArrayOf(-7f, -7f, .875f, .875f, .75f, .75f, .625f, .625f, .5f, .5f, -9f, -9f), data)
        gain.setGainDb(0.0, 100)
        gain.reset()
        val full = floatArrayOf(.25f, -.25f)
        gain.process(full)
        assertContentEquals(floatArrayOf(.25f, -.25f), full)
    }

    @Test fun balancePreservesCenterAndDoesNotCrossChannels() {
        val balance = PcmStereoBalance(stereo)
        val input = floatArrayOf(.3f, -.7f)
        balance.process(input)
        assertContentEquals(floatArrayOf(.3f, -.7f), input)
        balance.setBalance(-1.0); balance.process(input)
        assertEquals(.3f, input[0]); assertTrue(input[1] == 0f)
        balance.setBalance(1.0)
        val other = floatArrayOf(.4f, -.6f); balance.process(other)
        assertContentEquals(floatArrayOf(0f, -.6f), other)
        assertFailsWith<IllegalArgumentException> { PcmStereoBalance(mono) }
    }

    @Test fun echoHasExactDelayFeedbackAndIndependentChannelState() {
        val echo = PcmEcho(stereo, 3, feedback = .5, dryGain = 0.0, wetGain = 1.0)
        val data = FloatArray(24); data[0] = 1f
        echo.process(data)
        assertEquals(24, echo.bufferBytes)
        for (frame in 0 until 12) {
            val expected = when (frame) { 3 -> 1f; 6 -> .5f; 9 -> .25f; else -> 0f }
            assertEquals(expected, data[frame * 2]); assertEquals(0f, data[frame * 2 + 1])
        }
        assertTrue(echo.hasTail)
        echo.reset(); assertFalse(echo.hasTail)
        val silence = FloatArray(24); echo.process(silence)
        assertTrue(silence.all { it == 0f })
        val once = PcmEcho(mono, 2, dryGain = 0.0, wetGain = 1.0)
        once.process(floatArrayOf(1f, 0f)); assertTrue(once.hasTail)
        val tail = FloatArray(2); once.process(tail)
        assertContentEquals(floatArrayOf(1f, 0f), tail); assertFalse(once.hasTail)
    }

    @Test fun invalidInputAndConfigurationDoNotPoisonHistory() {
        val effect = PcmEcho(mono, 5, feedback = .7)
        val reference = PcmEcho(mono, 5, feedback = .7)
        effect.process(floatArrayOf(.5f)); reference.process(floatArrayOf(.5f))
        assertFailsWith<IllegalArgumentException> { effect.process(floatArrayOf(Float.NaN)) }
        assertFailsWith<IllegalArgumentException> { effect.setMix(1.0, 1.0, .5) }
        val first = FloatArray(31); val second = FloatArray(31)
        effect.process(first); reference.process(second); assertContentEquals(first, second)
        val gain = PcmGain(stereo)
        val outside = floatArrayOf(Float.NaN, Float.NaN, .2f, -.2f)
        gain.process(outside, 1, 1)
        assertEquals(.2f, outside[2]); assertTrue(outside[0].isNaN())
        assertFailsWith<IllegalArgumentException> { gain.process(FloatArray(3)) }
        assertFailsWith<IllegalArgumentException> { gain.process(FloatArray(4), 2, 1) }
    }

    @Test fun echoChecksStorageBeforeAllocating() {
        val error = assertFailsWith<AudioException> { PcmEcho(PcmFormat(384000, 8), 384000 * 5, maximumBufferBytes = 1024) }
        assertEquals(AudioFailure.Limit, error.kind)
        assertFailsWith<IllegalArgumentException> { PcmEcho(mono, 0) }
        assertFailsWith<IllegalArgumentException> { PcmEcho(mono, 48000 * 6) }
        assertFailsWith<IllegalArgumentException> { PcmEcho(mono, 20, wetGain = Double.NaN) }
    }

    @Test fun linkedLimiterKeepsTheStereoImageAndReleasesGain() {
        val limiter = PcmPeakLimiter(stereo, .9f, 10.0)
        val overload = floatArrayOf(.5f, 2f)
        limiter.process(overload)
        assertEquals(.225f, overload[0], .000001f); assertEquals(.9f, overload[1], .000001f)
        assertTrue(limiter.reductionDb > 6.0)
        val quiet = FloatArray(48000 * 2) { .1f }
        limiter.process(quiet)
        assertEquals(.1f, quiet.last(), .000001f); assertTrue(limiter.reductionDb < .001)
        val extremes = floatArrayOf(Float.MAX_VALUE, -Float.MAX_VALUE)
        limiter.process(extremes)
        assertTrue(extremes.all { it.isFinite() && abs(it) <= .9f })
        limiter.reset(); assertEquals(0.0, limiter.reductionDb)
    }

    @Test fun meterIsTransparentAndSnapshotsDoNotRetainCallerArrays() {
        val meter = PcmLevelMeter(stereo)
        val samples = FloatArray(9600 * 2) { index -> if (index % 2 == 0) (.5 * sin((index / 2) * 2 * PI * 1000 / 48000)).toFloat() else -.25f }
        val unchanged = samples.copyOf(); meter.process(samples); assertContentEquals(unchanged, samples)
        samples.fill(9f)
        val levels = meter.levels(true)
        assertEquals(9600, levels.frames); assertEquals(0, levels.clippedFrames)
        assertEquals(.5f, levels.peak[0], .000001f); assertEquals(.25f, levels.peak[1])
        assertEquals((.5 / sqrt(2.0)).toFloat(), levels.rms[0], .000001f)
        assertEquals(.25f, levels.rms[1], .000001f)
        assertEquals(0, meter.levels().frames)
        meter.process(floatArrayOf(1.1f, -1.2f, 1f, -1f))
        assertEquals(1, meter.levels().clippedFrames)
    }

    private fun magnitude(settings: PcmBiquadSettings, frequency: Double): Double {
        val samples = FloatArray(9600) { sin(it * 2 * PI * frequency / 48000).toFloat() }
        var before = 0.0
        for (index in 4800 until samples.size) before += samples[index].toDouble().pow(2)
        PcmBiquad(mono, settings).process(samples)
        var after = 0.0
        for (index in 4800 until samples.size) after += samples[index].toDouble().pow(2)
        return sqrt(after / before)
    }

    @Test fun filterResponsesHaveExpectedPassStopAndNotchBehavior() {
        fun settings(type: PcmBiquadType) = PcmBiquadSettings(type, 1000.0)
        assertEquals(1 / sqrt(2.0), magnitude(settings(PcmBiquadType.LowPass), 1000.0), .0002)
        assertEquals(1 / sqrt(2.0), magnitude(settings(PcmBiquadType.HighPass), 1000.0), .0002)
        assertTrue(magnitude(settings(PcmBiquadType.LowPass), 100.0) > .99)
        assertTrue(magnitude(settings(PcmBiquadType.LowPass), 6000.0) < .03)
        assertTrue(magnitude(settings(PcmBiquadType.HighPass), 100.0) < .02)
        assertEquals(1.0, magnitude(settings(PcmBiquadType.BandPass), 1000.0), .0002)
        assertTrue(magnitude(settings(PcmBiquadType.Notch), 1000.0) < .00001)
        assertEquals(1.0, magnitude(settings(PcmBiquadType.AllPass), 6000.0), .0002)
        assertEquals(10.0.pow(12.0 / 20), magnitude(PcmBiquadSettings(PcmBiquadType.Peaking, 1000.0, gainDb = 12.0), 1000.0), .001)
    }

    @Test fun shelvesHaveExpectedDcAndNyquistGain() {
        for (type in listOf(PcmBiquadType.LowShelf, PcmBiquadType.HighShelf)) {
            for (nyquist in listOf(false, true)) {
                val data = FloatArray(9600) { if (nyquist && it % 2 != 0) -1f else 1f }
                PcmBiquad(mono, PcmBiquadSettings(type, 1000.0, gainDb = 12.0)).process(data)
                val measured = sqrt((4800 until 9600).sumOf { data[it].toDouble().pow(2) } / 4800)
                val boosted = (type == PcmBiquadType.LowShelf) != nyquist
                assertEquals(if (boosted) 10.0.pow(.6) else 1.0, measured, .0005)
            }
        }
    }

    @Test fun oppositePeakingFiltersCancelAndResetRemovesTail() {
        val boost = PcmBiquad(mono, PcmBiquadSettings(PcmBiquadType.Peaking, 1700.0, q = 2.0, gainDb = 12.0))
        val cut = PcmBiquad(mono, PcmBiquadSettings(PcmBiquadType.Peaking, 1700.0, q = 2.0, gainDb = -12.0))
        val data = FloatArray(5000) { (sin(it * .07) + .1 * cos(it * .9)).toFloat() }
        val reference = data.copyOf(); boost.process(data); cut.process(data)
        for (index in data.indices) assertEquals(reference[index], data[index], .00001f)
        assertTrue(boost.hasTail); boost.reset(); assertFalse(boost.hasTail)
        val silence = FloatArray(100); boost.process(silence); assertTrue(silence.all { it == 0f })
    }

    @Test fun chainingIsIndependentOfBlockBoundariesIncludingParameterRamps() {
        fun chain(): PcmEffectChain {
            val gain = PcmGain(stereo).apply { setGainDb(-9.0, 257) }
            val filter = PcmBiquad(stereo, PcmBiquadSettings(PcmBiquadType.LowPass, 1700.0))
                .apply { configure(PcmBiquadSettings(PcmBiquadType.Peaking, 2300.0, q = .8, gainDb = 3.0), 513) }
            return PcmEffectChain(stereo, listOf(gain, filter, PcmStereoBalance(stereo, .3),
                PcmEcho(stereo, 31, -.33, .7, .4), PcmPeakLimiter(stereo, .8f, 17.0)))
        }
        val input = FloatArray(8000) { index -> if (index % 2 == 0) (.8 * sin((index / 2) * .1)).toFloat() else (.3 * cos((index / 2) * .07)).toFloat() }
        val full = input.copyOf(); chain().process(full)
        val split = input.copyOf(); val effect = chain(); val chunks = intArrayOf(1, 3, 7, 128, 19)
        var offset = 0; var sequence = 0
        while (offset < split.size / 2) {
            val count = minOf(chunks[sequence++ % chunks.size], split.size / 2 - offset)
            effect.process(split, offset, count); offset += count
        }
        assertContentEquals(full, split)
    }

    @Test fun invalidFilterUpdatesLeaveTheLastValidConfigurationInPlace() {
        val valid = PcmBiquadSettings(PcmBiquadType.LowPass, 1000.0)
        val effect = PcmBiquad(mono, valid)
        assertFailsWith<IllegalArgumentException> { effect.configure(valid.copy(frequencyHz = Double.NaN)) }
        assertFailsWith<IllegalArgumentException> { effect.configure(valid.copy(frequencyHz = 24000.0)) }
        assertFailsWith<IllegalArgumentException> { effect.configure(valid.copy(q = 0.0)) }
        assertEquals(valid, effect.settings)
        val input = FloatArray(1000) { sin(it * .5).toFloat() }; val reference = input.copyOf()
        effect.process(input); PcmBiquad(mono, valid).process(reference); assertContentEquals(reference, input)
        assertFailsWith<IllegalArgumentException> { PcmEffectChain(mono, listOf(effect, effect)) }
        assertFailsWith<IllegalArgumentException> { PcmEffectChain(stereo, listOf(effect)) }
    }

    @Test fun nestedChainsKeepStageAndStateOwnershipBounds() {
        val shared = PcmGain(mono)
        val child = PcmEffectChain(mono, listOf(shared))
        assertFailsWith<IllegalArgumentException> { PcmEffectChain(mono, listOf(child, shared)) }
        val many = List(5) { PcmEffectChain(mono, List(8) { PcmGain(mono) }) }
        assertFailsWith<IllegalArgumentException> { PcmEffectChain(mono, many) }
        assertFailsWith<IllegalArgumentException> { PcmEffectChain(stereo, listOf(PcmEffectChain(mono, emptyList()))) }
        var nested = PcmEffectChain(mono, listOf(PcmGain(mono, 20 * log10(.5))))
        repeat(1000) { nested = PcmEffectChain(mono, listOf(nested)) }
        val sample = floatArrayOf(1f); nested.process(sample)
        assertEquals(.5f, sample[0]); nested.reset(); assertFalse(nested.hasTail)
    }

    @Test fun finiteHeadroomSurvivesLargeGainAndZeroLengthRegionsAreInert() {
        val gain = PcmGain(mono, 60.0); val values = floatArrayOf(Float.MAX_VALUE, -Float.MAX_VALUE)
        gain.process(values); assertTrue(values.all { it.isFinite() })
        val echo = PcmEcho(mono, 2)
        echo.process(floatArrayOf(Float.NaN), 1, 0); assertFalse(echo.hasTail)
        val limiter = PcmPeakLimiter(mono); limiter.process(values)
        assertTrue(values.all { it.isFinite() && abs(it) <= .98f })
        assertFailsWith<IllegalArgumentException> { gain.setGainDb(Double.POSITIVE_INFINITY) }
    }
}
