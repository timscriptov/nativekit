package com.mcal.audio

import kotlin.math.*
import kotlin.test.*

class PcmConverterTest {
    private val mono = PcmFormat(48000, 1)

    private fun convert(
        converter: PcmConverter, source: FloatArray, inputBlock: Int = 997, outputBlock: Int = 509,
        lateEnd: Boolean = false,
    ): FloatArray {
        val channels = converter.outputFormat.channels
        val result = ArrayList<Float>()
        val output = FloatArray((outputBlock + 4) * channels) { -19f }
        val sourceFrames = source.size / converter.inputFormat.channels
        var position = 0
        var iterations = 0
        while (!converter.finished) {
            assertTrue(++iterations < 200000, "Conversion did not terminate")
            val count = min(inputBlock, sourceFrames - position)
            val conversion = converter.process(source, output, position, count, 2, outputBlock,
                endOfInput = if (lateEnd) count == 0 else position + count == sourceFrames)
            assertTrue(conversion.consumedFrames in 0..count && conversion.producedFrames in 0..outputBlock)
            assertEquals(converter.finished, conversion.finished)
            position += conversion.consumedFrames
            for (index in 2 * channels until (2 + conversion.producedFrames) * channels) result.add(output[index])
            for (index in 0 until 2 * channels) assertEquals(-19f, output[index])
            for (index in (outputBlock + 2) * channels until output.size) assertEquals(-19f, output[index])
            assertTrue(conversion.finished || conversion.consumedFrames > 0 || conversion.producedFrames > 0, "No progress with available output space")
        }
        assertEquals(sourceFrames, position)
        assertEquals(sourceFrames.toLong(), converter.inputFramesAccepted)
        assertEquals(result.size.toLong() / channels, converter.outputFramesProduced)
        assertEquals((sourceFrames.toLong() * converter.outputFormat.sampleRate + converter.inputFormat.sampleRate - 1) / converter.inputFormat.sampleRate,
            converter.outputFramesProduced)
        return result.toFloatArray()
    }

    @Test fun equalRatesHaveNoLookaheadAndMapOnlyWholeRequestedFrames() {
        val converter = PcmConverter(PcmFormat(48000, 2), mono)
        assertEquals(0, converter.lookaheadFrames)
        val input = floatArrayOf(91f, 93f, .4f, -.2f, 1f, 3f, 95f, 97f)
        val output = FloatArray(4) { -9f }
        val first = converter.process(input, output, 1, 2, 1, 1, endOfInput = true)
        assertEquals(PcmConversion(1, 1, false), first)
        assertEquals(.1f, output[1], .000001f)
        val second = converter.process(input, output, 2, 1, 2, 1, endOfInput = true)
        assertEquals(PcmConversion(1, 1, true), second)
        assertContentEquals(floatArrayOf(-9f, output[1], 2f, -9f), output)
        assertEquals(PcmConversion(0, 0, true), converter.process(FloatArray(0), output))
        assertFailsWith<IllegalArgumentException> { converter.process(floatArrayOf(1f, 1f), output) }
    }

    @Test fun channelMatricesAreImmutableAndPreserveIndependentSignals() {
        val source = mutableListOf(1.0, 2.0, -1.0, 0.0, 0.0, 1.0)
        val matrix = PcmChannelMatrix(3, 2, source)
        source.fill(0.0)
        assertEquals(2.0, matrix[0, 1])
        val custom = PcmConverter(PcmFormat(48000, 3), PcmFormat(48000, 2), matrix = matrix)
        assertContentEquals(floatArrayOf(3f, 2f, -4f, 3f), convert(custom, floatArrayOf(1f, 2f, 2f, -1f, 0f, 3f)))
        val duplicate = PcmConverter(mono, PcmFormat(48000, 2))
        assertContentEquals(floatArrayOf(.2f, .2f, -.8f, -.8f), convert(duplicate, floatArrayOf(.2f, -.8f)))
        val identity = PcmConverter(PcmFormat(48000, 8), PcmFormat(48000, 8))
        val frame = FloatArray(8) { it.toFloat() }
        assertContentEquals(frame, convert(identity, frame))
    }

    @Test fun ambiguousLayoutsRequireAnExplicitMatrix() {
        val error = assertFailsWith<AudioException> { PcmConverter(PcmFormat(48000, 6), PcmFormat(48000, 2)) }
        assertEquals(AudioFailure.Unsupported, error.kind)
        assertFailsWith<IllegalArgumentException> { PcmChannelMatrix(2, 1, listOf(1.0)) }
        assertFailsWith<IllegalArgumentException> { PcmChannelMatrix(1, 1, listOf(Double.NaN)) }
        assertFailsWith<IllegalArgumentException> { PcmChannelMatrix(1, 1, listOf(17.0)) }
        assertFailsWith<IllegalArgumentException> { PcmConverter(mono, mono, matrix = PcmChannelMatrix.default(2, 2)) }
    }

    @Test fun rationalClockAndEofPreserveExactDuration() {
        for ((sourceRate, targetRate) in listOf(44100 to 48000, 48000 to 44100, 8000 to 384000, 384000 to 8000)) {
            for (frames in listOf(0, 1, 2, 7, 97)) {
                val converter = PcmConverter(PcmFormat(sourceRate, 1), PcmFormat(targetRate, 1))
                val result = convert(converter, FloatArray(frames) { .5f }, 3, 7)
                assertTrue(result.all { it.isFinite() })
            }
        }
        val converter = PcmConverter(PcmFormat(44100, 1), mono)
        assertEquals(48000, convert(converter, FloatArray(44100) { .2f }).size)
    }

    @Test fun outputIsIndependentOfBlockSizesAndEndNotificationTiming() {
        val source = FloatArray(1031 * 2) { (.3 * sin(it * .17) + .1 * cos(it * .37)).toFloat() }
        for ((sourceRate, targetRate) in listOf(44100 to 48000, 48000 to 8000, 8000 to 48000)) {
            val input = PcmFormat(sourceRate, 2); val output = PcmFormat(targetRate, 2)
            val expected = convert(PcmConverter(input, output), source, 5000, 10000)
            for ((inputBlock, outputBlock) in listOf(1 to 1, 31 to 7, 997 to 13)) {
                assertContentEquals(expected, convert(PcmConverter(input, output), source, inputBlock, outputBlock))
                assertContentEquals(expected, convert(PcmConverter(input, output), source, inputBlock, outputBlock, lateEnd = true))
            }
        }
    }

    @Test fun inputHistoryIsCopiedAndCannotBeOverwrittenByTheCaller() {
        val inputFormat = PcmFormat(44100, 1)
        val original = FloatArray(16) { (it + 1) / 32f }
        val mutable = original.copyOf()
        val converter = PcmConverter(inputFormat, mono)
        assertEquals(PcmConversion(16, 0, false), converter.process(mutable, FloatArray(0)))
        mutable.fill(-9f)
        val flushed = FloatArray(100)
        val end = converter.process(FloatArray(0), flushed, endOfInput = true)
        assertTrue(end.finished)
        assertContentEquals(convert(PcmConverter(inputFormat, mono), original), flushed.copyOf(end.producedFrames))
    }

    @Test fun sourceBackpressureIsBoundedEvenWithNoOutputSpace() {
        val input = FloatArray(100000) { .5f }
        val converter = PcmConverter(PcmFormat(48000, 1), PcmFormat(8000, 1))
        val bytes = converter.bufferBytes
        val first = converter.process(input, FloatArray(0), endOfInput = true)
        assertTrue(first.consumedFrames in 1 until input.size)
        assertEquals(0, first.producedFrames); assertFalse(first.finished)
        val blocked = converter.process(input, FloatArray(0), first.consumedFrames, input.size - first.consumedFrames, endOfInput = true)
        assertEquals(PcmConversion(0, 0, false), blocked)
        val expected = convert(PcmConverter(PcmFormat(48000, 1), PcmFormat(8000, 1)), input)
        val output = FloatArray(expected.size)
        val completed = converter.process(input, output, first.consumedFrames, input.size - first.consumedFrames, endOfInput = true)
        assertEquals(PcmConversion(input.size - first.consumedFrames, expected.size, true), completed)
        assertContentEquals(expected, output); assertEquals(bytes, converter.bufferBytes)
        val direct = PcmConverter(mono, mono)
        assertEquals(PcmConversion(0, 0, false), direct.process(input, FloatArray(0), endOfInput = true))
    }

    @Test fun validationRejectsTheEntireSliceBeforeChangingState() {
        val format = PcmFormat(44100, 1)
        val converter = PcmConverter(format, mono)
        val reference = PcmConverter(format, mono)
        val prefix = FloatArray(7) { .25f }
        converter.process(prefix, FloatArray(0)); reference.process(prefix, FloatArray(0))
        assertFailsWith<IllegalArgumentException> { converter.process(floatArrayOf(.1f, Float.NaN), FloatArray(5)) }
        assertEquals(7, converter.inputFramesAccepted); assertEquals(0, converter.outputFramesProduced)
        val aliased = FloatArray(99)
        assertFailsWith<IllegalArgumentException> { converter.process(aliased, aliased) }
        assertFailsWith<IllegalArgumentException> { converter.process(prefix, FloatArray(5), inputOffsetFrames = 8) }
        assertFailsWith<IllegalArgumentException> { converter.process(prefix, FloatArray(5), outputFrames = 6) }
        val a = FloatArray(100); val b = FloatArray(100)
        val one = converter.process(prefix, a, endOfInput = true)
        val two = reference.process(prefix, b, endOfInput = true)
        assertEquals(one, two); assertContentEquals(a, b)
        assertFailsWith<IllegalArgumentException> { converter.process(prefix, a) }
    }

    @Test fun validationDoesNotReadOutsideTheSelectedInputSlice() {
        val converter = PcmConverter(mono, mono)
        val output = FloatArray(2)
        assertEquals(PcmConversion(2, 2, true), converter.process(floatArrayOf(Float.NaN, .2f, -.3f, Float.POSITIVE_INFINITY), output, 1, 2, endOfInput = true))
        assertContentEquals(floatArrayOf(.2f, -.3f), output)
        assertFailsWith<IllegalArgumentException> { PcmConverter(PcmFormat(48000, 2), mono).process(FloatArray(3), output) }
    }

    @Test fun resetDiscardsHistoryPhaseAndEndState() {
        val source = FloatArray(509) { sin(it * .27).toFloat() }
        val input = PcmFormat(44100, 1)
        val converter = PcmConverter(input, mono)
        converter.process(source, FloatArray(7))
        converter.reset()
        assertFalse(converter.finished); assertEquals(0, converter.inputFramesAccepted); assertEquals(0, converter.outputFramesProduced)
        val expected = convert(PcmConverter(input, mono), source)
        assertContentEquals(expected, convert(converter, source))
        converter.reset()
        assertContentEquals(expected, convert(converter, source, 7, 11))
    }

    private fun rms(data: FloatArray, start: Int, end: Int): Double = sqrt((start until end).sumOf { data[it].toDouble().pow(2) } / (end - start))
    private fun toneMagnitude(data: FloatArray, sampleRate: Int, frequency: Double, start: Int, end: Int): Double {
        var real = 0.0; var imaginary = 0.0
        for (frame in start until end) {
            val angle = 2 * PI * frequency * frame / sampleRate
            real += data[frame] * cos(angle); imaginary += data[frame] * sin(angle)
        }
        return 2 * sqrt(real * real + imaginary * imaginary) / (end - start)
    }

    @Test fun downsamplingPreservesPassbandAndRejectsAnAliasingTone() {
        val low = FloatArray(24000) { sin(it * 2 * PI * 1000 / 48000).toFloat() }
        val high = FloatArray(24000) { sin(it * 2 * PI * 18000 / 48000).toFloat() }
        fun resample(source: FloatArray) = convert(PcmConverter(mono, PcmFormat(8000, 1)), source)
        val pass = resample(low); val stop = resample(high)
        assertEquals(1 / sqrt(2.0), rms(pass, 1000, 3000), .001)
        assertTrue(rms(stop, 1000, 3000) < .001, "Aliased high-frequency energy leaked into output")
        assertEquals(1.0, toneMagnitude(pass, 8000, 1000.0, 1000, 3000), .001)
    }

    @Test fun upsamplingPreservesTonePhaseAndSuppressesImaging() {
        val source = FloatArray(2400) { sin(it * 2 * PI * 1000 / 8000).toFloat() }
        val result = convert(PcmConverter(PcmFormat(8000, 1), mono), source)
        var error = 0.0
        for (index in 2400 until 12000) error += (result[index] - sin(index * 2 * PI * 1000 / 48000)).pow(2)
        assertTrue(sqrt(error / 9600) < .001, "Output time grid changed the tone phase")
        assertEquals(1.0, toneMagnitude(result, 48000, 1000.0, 2400, 12000), .001)
        assertTrue(toneMagnitude(result, 48000, 7000.0, 2400, 12000) < .001)
    }

    @Test fun channelsRemainIndependentThroughTheFilterAndMixing() {
        val source = FloatArray(4410 * 2) { if (it % 2 == 0) .5f else 0f }
        val result = convert(PcmConverter(PcmFormat(44100, 2), PcmFormat(48000, 2)), source)
        for (index in 400 until result.size - 400 step 2) {
            assertEquals(.5f, result[index], .000001f); assertEquals(0f, result[index + 1])
        }
        val averaged = convert(PcmConverter(PcmFormat(44100, 2), mono), source)
        for (index in 200 until averaged.size - 200) assertEquals(.25f, averaged[index], .000001f)
    }

    @Test fun storageAndQualityOptionsAreCheckedBeforeLargeAllocation() {
        val error = assertFailsWith<AudioException> {
            PcmConverter(PcmFormat(384000, 8), PcmFormat(8000, 8), PcmConversionOptions(64, 1024, maximumBufferBytes = 1024))
        }
        assertEquals(AudioFailure.Limit, error.kind)
        assertFailsWith<AudioException> { PcmConverter(mono, mono, PcmConversionOptions(maximumBufferBytes = 0)) }
        assertFailsWith<IllegalArgumentException> { PcmConversionOptions(filterHalfTaps = 0) }
        assertFailsWith<IllegalArgumentException> { PcmConversionOptions(phaseCount = 10000) }
        assertFailsWith<IllegalArgumentException> { PcmConversionOptions(rollOff = Double.NaN) }
        assertFailsWith<IllegalArgumentException> { PcmConversionOptions(rollOff = 1.0) }
    }
}
