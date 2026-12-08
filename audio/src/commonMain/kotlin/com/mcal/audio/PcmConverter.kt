package com.mcal.audio

import kotlin.math.*

public data class PcmConversionOptions(
    /** Filter radius at the lower sample rate. Larger values trade work for a narrower transition band. */
    public val filterHalfTaps: Int = 24,
    public val phaseCount: Int = 256,
    /** Cutoff relative to the lower Nyquist frequency; reserves a filter transition band. */
    public val rollOff: Double = .94,
    public val maximumBufferBytes: Int = 16 * 1024 * 1024,
) {
    init {
        require(filterHalfTaps in 8..64 && phaseCount in 32..1024)
        require(rollOff.isFinite() && rollOff in .5.. .99)
        require(maximumBufferBytes in 0..64 * 1024 * 1024)
    }
}

/** Immutable output-major matrix: coefficient(output, input) multiplies that input channel.
 * Channel counts do not identify a speaker layout; layouts beyond mono/stereo require an explicit matrix.
 */
public class PcmChannelMatrix(
    public val inputChannels: Int,
    public val outputChannels: Int,
    coefficients: List<Double>,
) {
    private val weights: DoubleArray
    init {
        require(inputChannels in 1..8 && outputChannels in 1..8)
        require(coefficients.size == inputChannels * outputChannels)
        require(coefficients.all { it.isFinite() && abs(it) <= 16.0 })
        weights = coefficients.toDoubleArray()
    }
    public operator fun get(output: Int, input: Int): Double {
        require(output in 0 until outputChannels && input in 0 until inputChannels)
        return weights[output * inputChannels + input]
    }
    internal val bufferBytes: Long get() = weights.size * 8L
    internal fun mapFrame(input: FloatArray, inputIndex: Int, output: FloatArray, outputIndex: Int) {
        for (channel in 0 until outputChannels) {
            var value = 0.0
            for (source in 0 until inputChannels) value += input[inputIndex + source].toDouble() * weights[channel * inputChannels + source]
            output[outputIndex + channel] = pcmFloat(value)
        }
    }
    public companion object {
        /** Identity, mono duplication or a stereo average. No implicit surround-layout guess. */
        public fun default(inputChannels: Int, outputChannels: Int): PcmChannelMatrix {
            require(inputChannels in 1..8 && outputChannels in 1..8)
            if (inputChannels != outputChannels && !(inputChannels == 1 && outputChannels == 2) && !(inputChannels == 2 && outputChannels == 1))
                throw AudioException(AudioFailure.Unsupported, "An explicit channel matrix is required for this layout")
            return PcmChannelMatrix(inputChannels, outputChannels, List(inputChannels * outputChannels) { index ->
                when {
                    inputChannels == outputChannels -> if (index / inputChannels == index % inputChannels) 1.0 else 0.0
                    inputChannels == 1 -> 1.0
                    else -> .5
                }
            })
        }
    }
}

public data class PcmConversion(public val consumedFrames: Int, public val producedFrames: Int, public val finished: Boolean)

internal fun pcmLookahead(input: PcmFormat, output: PcmFormat, options: PcmConversionOptions): Int =
    if (input.sampleRate == output.sampleRate) 0 else ceil(options.filterHalfTaps * max(1.0, input.sampleRate.toDouble() / output.sampleRate)).toInt()
internal fun pcmConversionBytes(input: PcmFormat, output: PcmFormat, options: PcmConversionOptions, matrix: PcmChannelMatrix): Long {
    val radius = pcmLookahead(input, output, options)
    return matrix.bufferBytes + if (radius == 0) 0L else
        (options.phaseCount + 1L) * (radius * 2 + 1) * 4 + (radius * 2 + 3L) * output.channels * 4 + output.channels * 8L
}

/** Bounded, streaming Float32 sample-rate/channel conversion, shared by Native and Wasm.
 * Serialize process/reset on one worker. Caller arrays are never retained.
 *
 * A centered Blackman-windowed sinc filter suppresses aliases/images. Its phase table is
 * interpolated; the time cursor uses an exact integer ratio, independent of block boundaries.
 * Samples outside the source are zero. EOF emits exactly ceil(sourceFrames * outRate / inRate)
 * frames, without appending a filter tail or shifting the source time origin.
 */
public class PcmConverter(
    public val inputFormat: PcmFormat,
    public val outputFormat: PcmFormat,
    options: PcmConversionOptions = PcmConversionOptions(),
    matrix: PcmChannelMatrix = PcmChannelMatrix.default(inputFormat.channels, outputFormat.channels),
) {
    private val matrix = matrix
    private val sameRate = inputFormat.sampleRate == outputFormat.sampleRate
    private val phases = options.phaseCount
    /** Source frames needed beyond the next output's source position; zero for equal rates. */
    public val lookaheadFrames: Int = pcmLookahead(inputFormat, outputFormat, options)
    private val taps = if (sameRate) 0 else lookaheadFrames * 2 + 1
    private val capacity = if (sameRate) 0 else taps + 2
    /** Retained PCM, coefficient and scratch arrays, excluding objects and caller arrays. */
    public val bufferBytes: Long = pcmConversionBytes(inputFormat, outputFormat, options, matrix)
    private val coefficients: FloatArray
    private val history: FloatArray
    private val sums: DoubleArray
    public var inputFramesAccepted: Long = 0
        private set
    public var outputFramesProduced: Long = 0
        private set
    private var retainedStart = 0L
    private var center = 0L
    private var phaseNumerator = 0
    private var ended = false
    public val finished: Boolean get() = ended && (sameRate || center >= inputFramesAccepted)

    init {
        require(matrix.inputChannels == inputFormat.channels && matrix.outputChannels == outputFormat.channels)
        if (bufferBytes > options.maximumBufferBytes) throw AudioException(AudioFailure.Limit, "PCM converter exceeds its storage budget")
        coefficients = FloatArray(if (sameRate) 0 else (phases + 1) * taps)
        history = FloatArray(capacity * outputFormat.channels)
        sums = DoubleArray(if (sameRate) 0 else outputFormat.channels)
        if (!sameRate) buildFilter(options.rollOff)
    }

    /** Accepts a prefix and/or produces a prefix. Both counts and offsets are whole frames.
     * Resubmit an unconsumed suffix; EOF takes effect only after this call's entire input is accepted.
     * An empty input with endOfInput=true flushes. Continue with empty input until finished.
     * Zero output capacity can fill only the bounded source history. Input and output must not alias.
     * Non-finite input rejects the whole requested slice before history changes.
     */
    public fun process(
        input: FloatArray, output: FloatArray,
        inputOffsetFrames: Int = 0, inputFrames: Int = input.size / inputFormat.channels - inputOffsetFrames,
        outputOffsetFrames: Int = 0, outputFrames: Int = output.size / outputFormat.channels - outputOffsetFrames,
        endOfInput: Boolean = false,
    ): PcmConversion {
        requireFrames(input, inputFormat.channels, inputOffsetFrames, inputFrames)
        requireFrames(output, outputFormat.channels, outputOffsetFrames, outputFrames)
        require(input !== output || inputFrames == 0 || outputFrames == 0) { "Input and output arrays must be distinct" }
        require(!ended || inputFrames == 0) { "Input has already ended; reset before starting a new source" }
        require(inputFrames.toLong() <= Long.MAX_VALUE - inputFramesAccepted && outputFrames.toLong() <= Long.MAX_VALUE - outputFramesProduced)
        requireFinite(input, inputFormat.channels, inputOffsetFrames, inputFrames)
        if (sameRate) {
            val count = min(inputFrames, outputFrames)
            repeat(count) { matrix.mapFrame(input, (inputOffsetFrames + it) * inputFormat.channels, output, (outputOffsetFrames + it) * outputFormat.channels) }
            inputFramesAccepted += count; outputFramesProduced += count
            if (endOfInput && count == inputFrames) ended = true
            return PcmConversion(count, count, finished)
        }
        var consumed = 0
        var produced = 0
        while (true) {
            if (endOfInput && consumed == inputFrames) ended = true
            if (produced < outputFrames && canProduce()) {
                renderFrame(output, (outputOffsetFrames + produced) * outputFormat.channels)
                produced++; outputFramesProduced++
                val nextPhase = phaseNumerator + inputFormat.sampleRate
                val advance = nextPhase / outputFormat.sampleRate
                center = if (advance.toLong() > Long.MAX_VALUE - center) Long.MAX_VALUE else center + advance
                phaseNumerator = nextPhase % outputFormat.sampleRate
                discardHistory()
            } else if (consumed < inputFrames && inputFramesAccepted - retainedStart < capacity) {
                matrix.mapFrame(input, (inputOffsetFrames + consumed) * inputFormat.channels, history,
                    (inputFramesAccepted % capacity).toInt() * outputFormat.channels)
                consumed++; inputFramesAccepted++
                discardHistory()
            } else break
        }
        return PcmConversion(consumed, produced, finished)
    }

    public fun reset() {
        history.fill(0f); sums.fill(0.0)
        inputFramesAccepted = 0; outputFramesProduced = 0; retainedStart = 0; center = 0; phaseNumerator = 0; ended = false
    }

    private fun canProduce(): Boolean = if (ended) center < inputFramesAccepted else inputFramesAccepted > center && inputFramesAccepted - center > lookaheadFrames
    private fun discardHistory() { retainedStart = min(inputFramesAccepted, max(0, center - lookaheadFrames)) }

    private fun renderFrame(output: FloatArray, index: Int) {
        sums.fill(0.0)
        val phase = phaseNumerator.toDouble() * phases / outputFormat.sampleRate
        val row = phase.toInt()
        val fraction = phase - row
        val windowStart = center - lookaheadFrames
        val firstTap = max(0, retainedStart - windowStart).toInt()
        val limit = min(taps.toLong(), inputFramesAccepted - windowStart).toInt()
        var slot = ((windowStart + firstTap) % capacity).toInt() * outputFormat.channels
        for (tap in firstTap until limit) {
            val a = coefficients[row * taps + tap].toDouble()
            val weight = a + (coefficients[(row + 1) * taps + tap] - a) * fraction
            for (channel in sums.indices) sums[channel] += history[slot + channel].toDouble() * weight
            slot += outputFormat.channels
            if (slot == history.size) slot = 0
        }
        for (channel in sums.indices) output[index + channel] = pcmFloat(sums[channel])
    }

    private fun buildFilter(rollOff: Double) {
        // Windowed-sinc bandlimited interpolation; the lookup table holds phase rows.
        // https://ccrma.stanford.edu/~jos/resample/
        val cutoff = min(1.0, outputFormat.sampleRate.toDouble() / inputFormat.sampleRate) * rollOff
        val row = DoubleArray(taps)
        for (phase in 0..phases) {
            val fraction = phase.toDouble() / phases
            var sum = 0.0
            for (tap in row.indices) {
                val distance = tap - lookaheadFrames - fraction
                val window = if (abs(distance) >= lookaheadFrames) 0.0 else
                    .42 + .5 * cos(PI * distance / lookaheadFrames) + .08 * cos(2 * PI * distance / lookaheadFrames)
                val sinc = if (abs(distance) < 1e-12) cutoff else sin(PI * cutoff * distance) / (PI * distance)
                row[tap] = sinc * window; sum += row[tap]
            }
            for (tap in row.indices) coefficients[phase * taps + tap] = (row[tap] / sum).toFloat()
        }
    }
}
