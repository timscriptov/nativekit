@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.mcal.audio

import com.mcal.runtime.AsyncCloseable
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlin.coroutines.CoroutineContext
import kotlin.math.*
import kotlin.test.*

class AudioMixerTest {
    private val stereo = PcmFormat(48000, 2)
    private val mono = PcmFormat(48000, 1)
    private fun options(maximumChannels: Int = 32, maximumBufferBytes: Int = 1024 * 1024) = AudioMixerOptions(
        output = AudioStreamOptions(queueFrames = 128), blockFrames = 16, maximumChannels = maximumChannels,
        maximumBufferBytes = maximumBufferBytes, limiterThreshold = null,
    )
    private class Driver(
        context: CoroutineContext, val format: PcmFormat, settings: AudioRuntimeOptions = AudioRuntimeOptions(),
    ) : AudioRuntime {
        val scope = CoroutineScope(context + SupervisorJob())
        val lifetime = AudioLifetime(settings)
        val outputs = mutableListOf<Output>()
        var opening: CompletableDeferred<Unit>? = null
        var allowWrites = true
        var autoProcess = true
        override val capabilities = AudioCapabilities(true, false, false, false, false)
        override suspend fun devices(refresh: Boolean) = AudioDeviceCatalog(1, "test", emptyList(), false)
        override suspend fun openInput(options: AudioStreamOptions): AudioInput = throw AudioException(AudioFailure.Unsupported, "No test microphone")
        override suspend fun activate(): Boolean = true
        override fun nowNanos(): Long = 0
        override suspend fun openOutput(options: AudioStreamOptions): AudioOutput = openAudio(lifetime, scope, options) { lease ->
            var result: Output? = null
            try {
                result = lifetime.create { Output(this, lease).also { outputs += it } }
                opening?.await(); result
            } catch (error: Throwable) { withContext(NonCancellable) { result?.closeAndJoin() }; throw error }
        }
        override suspend fun openMixer(options: AudioMixerOptions): AudioMixer = openAudioMixer(lifetime, scope, options) { openOutput(options.output) }
        override suspend fun closeAndJoin() = lifetime.close(before = { scope.cancel() }) { scope.coroutineContext[Job]?.join() }
    }
    private class Output(private val owner: Driver, private val lease: AudioLease) : AudioOutput {
        override val format = owner.format
        override val deviceId = "test-output"
        override val queueFrames = 128
        override val callbackFrames: Int? = null
        private val mutableState = MutableStateFlow<AudioStreamState>(AudioStreamState.Running)
        override val state = mutableState.asStateFlow()
        val pcm = mutableListOf<Float>()
        val permit = MutableStateFlow(owner.allowWrites)
        private val processed = MutableStateFlow(0L)
        var submitted = 0L
        var isClosed = false
        var closeCount = 0
        var activeDrains = 0
        private var error: AudioException? = null
        private fun alive() { if (isClosed) throw closed(); error?.let { throw it } }
        fun advance(frames: Long = submitted) { processed.value = minOf(frames, submitted) }
        fun fail() {
            val error = AudioException(AudioFailure.DeviceLost, "Test device disconnected")
            this.error = error; mutableState.value = AudioStreamState.Failed(error); permit.value = true; processed.value = Long.MAX_VALUE
        }
        override suspend fun write(samples: FloatArray, offsetFrames: Int, frames: Int): Int {
            permit.first { it }; alive()
            val count = minOf(frames, 7) // Force writeFully to handle partial device writes.
            for (index in offsetFrames * format.channels until (offsetFrames + count) * format.channels) pcm += samples[index].coerceIn(-1f, 1f)
            submitted += count
            if (owner.autoProcess) processed.value = submitted
            return count
        }
        override suspend fun drain() {
            alive(); val target = submitted; activeDrains++
            try { processed.first { it >= target }; alive() } finally { activeDrains-- }
        }
        override suspend fun stats(): AudioStats { alive(); return AudioStats(submitted, minOf(processed.value, submitted), submitted, 0, 0, 0, 0) }
        override suspend fun closeAndJoin() {
            if (isClosed) return
            isClosed = true; closeCount++; permit.value = true; processed.value = Long.MAX_VALUE
            lease.release(); owner.lifetime.retire(this); mutableState.value = AudioStreamState.Closed
        }
    }

    @Test fun independentlyQueuedSourcesMixIntoOneOwnedOutput() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), stereo, AudioRuntimeOptions(maximumStreams = 1))
        try {
            val mixer = driver.openMixer(options())
            val first = mixer.openChannel(mono, AudioMixerChannelOptions(queueFrames = 8, paused = true))
            val second = mixer.openChannel(mono, AudioMixerChannelOptions(queueFrames = 8, paused = true))
            first.writeFully(floatArrayOf(.2f, .3f, .4f)); second.writeFully(floatArrayOf(.1f, -.1f))
            first.finish(); second.finish(); first.setPaused(false); second.setPaused(false)
            first.drain(); second.drain()
            assertEquals(1, driver.outputs.size)
            val expected = floatArrayOf(.3f, .3f, .2f, .2f, .4f, .4f)
            driver.outputs.single().pcm.forEachIndexed { index, value -> assertEquals(expected[index], value, .000001f) }
            assertEquals(expected.size, driver.outputs.single().pcm.size)
            assertEquals(AudioMixerChannelState.Finished, first.state.value)
            assertEquals(3, first.stats().submittedOutputFrames); assertEquals(2, second.stats().submittedOutputFrames)
            mixer.closeAndJoin(); mixer.closeAndJoin()
            assertEquals(0, mixer.channelCount); assertEquals(0, mixer.bufferBytes)
            assertEquals(AudioMixerChannelState.Closed, first.state.value)
            assertEquals(1, driver.outputs.single().closeCount)
        } finally { driver.closeAndJoin() }
    }

    @Test fun pauseAppliesBackpressureAndMuteAdvancesSilentSourceFrames() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), stereo)
        try {
            val mixer = driver.openMixer(options())
            val source = mixer.openChannel(mono, AudioMixerChannelOptions(queueFrames = 4, paused = true, muted = true))
            source.writeFully(FloatArray(4) { .5f })
            val writing = async { source.writeFully(FloatArray(4) { .25f }) }
            runCurrent()
            assertFalse(writing.isCompleted); assertEquals(4, source.stats().queuedSourceFrames)
            assertTrue(driver.outputs.single().pcm.isEmpty())
            source.setPaused(false); writing.await(); source.finish(); source.drain()
            assertEquals(8, source.stats().submittedOutputFrames)
            assertEquals(16, driver.outputs.single().pcm.size); assertTrue(driver.outputs.single().pcm.all { it == 0f })
            assertEquals(8, source.levels().frames)
        } finally { driver.closeAndJoin() }
    }

    @Test fun sourceAndMasterControlsRunOnWholeFramesAndMetersSeeTheResult() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), stereo)
        try {
            val mixer = driver.openMixer(options())
            mixer.setGainDb(20 * log10(.5))
            val source = mixer.openChannel(mono, AudioMixerChannelOptions(queueFrames = 4, paused = true))
            source.setGainDb(20 * log10(.5), rampFrames = 4); source.setBalance(-1.0)
            source.writeFully(FloatArray(4) { .5f }); source.finish(); source.setPaused(false); source.drain()
            assertContentEquals(floatArrayOf(.21875f, 0f, .1875f, 0f, .15625f, 0f, .125f, 0f), driver.outputs.single().pcm.toFloatArray())
            assertEquals(.4375f, source.levels().peak[0]); assertEquals(.21875f, mixer.levels().peak[0])
            assertEquals(4, mixer.levels(true).frames); assertEquals(0, mixer.levels().frames)
        } finally { driver.closeAndJoin() }
    }

    @Test fun limiterLinksTheFinalMixedChannels() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), stereo)
        try {
            val mixer = driver.openMixer(options().copy(limiterThreshold = .8f))
            val a = mixer.openChannel(stereo, AudioMixerChannelOptions(paused = true))
            val b = mixer.openChannel(stereo, AudioMixerChannelOptions(paused = true))
            a.writeFully(floatArrayOf(.8f, .4f)); b.writeFully(floatArrayOf(.8f, .4f))
            a.finish(); b.finish(); a.setPaused(false); b.setPaused(false); a.drain(); b.drain()
            assertContentEquals(floatArrayOf(.8f, .4f), driver.outputs.single().pcm.toFloatArray())
        } finally { driver.closeAndJoin() }
    }

    @Test fun resamplingAcrossWrappedTinyQueuesMatchesTheStandaloneConverter() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono)
        try {
            val mixer = driver.openMixer(options())
            val format = PcmFormat(8000, 1)
            val source = mixer.openChannel(format, AudioMixerChannelOptions(queueFrames = 9))
            val input = FloatArray(97) { (.2 * sin(it * .23)).toFloat() }
            source.writeFully(input); source.finish(); source.drain()
            val expected = FloatArray(582)
            val conversion = PcmConverter(format, mono).process(input, expected, endOfInput = true)
            assertTrue(conversion.finished); assertEquals(expected.size, conversion.producedFrames)
            assertContentEquals(expected, driver.outputs.single().pcm.toFloatArray())
            assertEquals(97, source.stats().acceptedSourceFrames); assertEquals(582, source.stats().submittedOutputFrames)
        } finally { driver.closeAndJoin() }
    }

    @Test fun drainWaitsForDeviceSubmissionAndThenOsProcessing() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono).also { it.allowWrites = false; it.autoProcess = false }
        try {
            val mixer = driver.openMixer(options())
            val source = mixer.openChannel(mono, AudioMixerChannelOptions(queueFrames = 32, paused = true))
            source.writeFully(FloatArray(32) { .25f }); source.finish(); source.setPaused(false)
            val draining = async { source.drain() }; runCurrent()
            assertFalse(draining.isCompleted); assertEquals(16, source.stats().renderedOutputFrames)
            assertEquals(0, source.stats().submittedOutputFrames); assertEquals(AudioMixerChannelState.Finishing, source.state.value)
            val output = driver.outputs.single(); output.permit.value = true; runCurrent()
            assertEquals(32, source.stats().submittedOutputFrames); assertEquals(AudioMixerChannelState.Finished, source.state.value)
            assertFalse(draining.isCompleted); assertEquals(1, output.activeDrains)
            output.advance(); draining.await(); assertEquals(0, output.activeDrains)
        } finally { driver.closeAndJoin() }
    }

    @Test fun closingOneSourceCancelsItsOsDrainWithoutClosingOtherSources() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono).also { it.autoProcess = false }
        try {
            val mixer = driver.openMixer(options())
            val source = mixer.openChannel(mono)
            source.writeFully(floatArrayOf(.2f)); source.finish()
            val draining = async { runCatching { source.drain() } }; runCurrent()
            assertEquals(1, driver.outputs.single().activeDrains)
            source.closeAndJoin(); runCurrent()
            assertEquals(AudioFailure.Closed, (draining.await().exceptionOrNull() as AudioException).kind)
            assertEquals(0, driver.outputs.single().activeDrains); assertFalse(driver.outputs.single().isClosed)
            val next = mixer.openChannel(mono); next.writeFully(floatArrayOf(.3f)); next.finish(); runCurrent()
            driver.outputs.single().advance(); next.drain()
            assertEquals(2, driver.outputs.single().pcm.size)
        } finally { driver.closeAndJoin() }
    }

    @Test fun parentCloseJoinsBlockedWorkersAndWakesWritersAndDrains() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono).also { it.allowWrites = false }
        val mixer = driver.openMixer(options())
        val source = mixer.openChannel(mono, AudioMixerChannelOptions(queueFrames = 8))
        val writing = async { runCatching { source.writeFully(FloatArray(100) { .1f }) } }
        runCurrent()
        val draining = async { runCatching { source.drain() } }; runCurrent()
        assertFalse(writing.isCompleted); assertFalse(draining.isCompleted)
        driver.closeAndJoin(); runCurrent()
        assertEquals(AudioFailure.Closed, (writing.await().exceptionOrNull() as AudioException).kind)
        assertEquals(AudioFailure.Closed, (draining.await().exceptionOrNull() as AudioException).kind)
        assertEquals(AudioStreamState.Closed, mixer.state.value); assertEquals(AudioMixerChannelState.Closed, source.state.value)
        assertEquals(0, mixer.channelCount); assertEquals(0, mixer.bufferBytes)
        assertTrue(driver.outputs.single().isClosed); assertTrue(driver.scope.coroutineContext[Job]!!.isCompleted)
        driver.closeAndJoin()
    }

    @Test fun channelAndByteQuotasAreReclaimedOnClose() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), stereo, AudioRuntimeOptions(maximumStreams = 1))
        try {
            val mixer = driver.openMixer(options(maximumChannels = 1))
            val baseline = mixer.bufferBytes
            repeat(50) {
                val source = mixer.openChannel(mono, AudioMixerChannelOptions(queueFrames = 4, paused = true))
                assertTrue(mixer.bufferBytes > baseline)
                assertEquals(AudioFailure.Limit, assertFailsWith<AudioException> { mixer.openChannel(mono) }.kind)
                source.closeAndJoin(); source.closeAndJoin()
                assertEquals(baseline, mixer.bufferBytes); assertEquals(0, mixer.channelCount)
            }
            mixer.closeAndJoin()
            val next = driver.openMixer(options()); next.closeAndJoin()
        } finally { driver.closeAndJoin() }
    }

    @Test fun rootStorageBudgetIncludesLogicalSources() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), stereo, AudioRuntimeOptions(maximumStreams = 1, maximumBufferBytes = 65536))
        try {
            val mixer = driver.openMixer(options())
            val large = mixer.openChannel(stereo, AudioMixerChannelOptions(queueFrames = 4000, paused = true))
            assertEquals(AudioFailure.Limit, assertFailsWith<AudioException> { mixer.openChannel(stereo, AudioMixerChannelOptions(queueFrames = 1024)) }.kind)
            large.closeAndJoin()
            mixer.openChannel(stereo, AudioMixerChannelOptions(queueFrames = 1024)).closeAndJoin()
        } finally { driver.closeAndJoin() }
    }

    @Test fun failedMixerOrSourceConstructionDoesNotKeepOutputOrMemoryLeases() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), stereo, AudioRuntimeOptions(maximumStreams = 1))
        try {
            assertEquals(AudioFailure.Limit, assertFailsWith<AudioException> { driver.openMixer(options(maximumBufferBytes = 1)) }.kind)
            assertTrue(driver.outputs.single().isClosed)
            val mixer = driver.openMixer(options(maximumBufferBytes = 5000))
            assertEquals(AudioFailure.Limit, assertFailsWith<AudioException> { mixer.openChannel(stereo, AudioMixerChannelOptions(queueFrames = 2048)) }.kind)
            assertEquals(0, mixer.channelCount)
            mixer.openChannel(stereo, AudioMixerChannelOptions(queueFrames = 4)).closeAndJoin()
            assertEquals(AudioFailure.Unsupported, assertFailsWith<AudioException> { mixer.openChannel(PcmFormat(48000, 6)) }.kind)
        } finally { driver.closeAndJoin() }
    }

    @Test fun validationDoesNotAcceptAPrefixOfANonFiniteRequest() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono)
        try {
            val mixer = driver.openMixer(options())
            val source = mixer.openChannel(mono, AudioMixerChannelOptions(queueFrames = 1, paused = true))
            assertFailsWith<IllegalArgumentException> { source.writeFully(floatArrayOf(.2f, Float.NaN)) }
            assertEquals(0, source.stats().acceptedSourceFrames)
            assertEquals(AudioFailure.Unsupported, assertFailsWith<AudioException> { source.setBalance(.5) }.kind)
            source.writeFully(floatArrayOf(Float.NaN, .2f, Float.NaN), 1, 1); source.finish()
            assertEquals(AudioFailure.InvalidInput, assertFailsWith<AudioException> { source.write(floatArrayOf(.4f)) }.kind)
            source.setPaused(false); source.drain(); assertContentEquals(floatArrayOf(.2f), driver.outputs.single().pcm.toFloatArray())
        } finally { driver.closeAndJoin() }
    }

    @Test fun cancellationOfAWriterPreservesOnlyItsAcceptedPrefix() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono)
        try {
            val mixer = driver.openMixer(options())
            val source = mixer.openChannel(mono, AudioMixerChannelOptions(queueFrames = 4, paused = true))
            val writing = async { source.writeFully(FloatArray(99) { .1f }) }; runCurrent()
            writing.cancelAndJoin(); assertEquals(4, source.stats().acceptedSourceFrames)
            source.finish(); source.setPaused(false); source.drain()
            assertContentEquals(FloatArray(4) { .1f }, driver.outputs.single().pcm.toFloatArray())
        } finally { driver.closeAndJoin() }
    }

    @Test fun outputFailureIsObservedEvenWhenEverySourceIsIdle() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono)
        try {
            val mixer = driver.openMixer(options()); val source = mixer.openChannel(mono)
            runCurrent(); assertTrue(driver.outputs.single().pcm.isEmpty())
            driver.outputs.single().fail(); runCurrent()
            assertEquals(AudioFailure.DeviceLost, (mixer.state.value as AudioStreamState.Failed).error.kind)
            assertEquals(AudioFailure.DeviceLost, (source.state.value as AudioMixerChannelState.Failed).error.kind)
            assertEquals(AudioFailure.DeviceLost, assertFailsWith<AudioException> { source.write(floatArrayOf(.1f)) }.kind)
            assertEquals(AudioFailure.DeviceLost, assertFailsWith<AudioException> { mixer.openChannel(mono) }.kind)
            mixer.closeAndJoin()
        } finally { driver.closeAndJoin() }
    }

    @Test fun parentCloseCancelsADeviceOpenInProgress() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono).also { it.opening = CompletableDeferred() }
        val opening = async { runCatching { driver.openMixer(options()) } }; runCurrent()
        assertFalse(opening.isCompleted); assertFalse(driver.outputs.single().isClosed)
        driver.closeAndJoin(); runCurrent()
        assertTrue(opening.await().isFailure); assertTrue(driver.outputs.single().isClosed)
        assertEquals(1, driver.outputs.single().closeCount)
    }

    @Test fun cancellationAfterResourcePublicationClosesTheUnreturnedResource() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono)
        var closes = 0
        try {
            lateinit var caller: Deferred<AsyncCloseable>
            caller = async(start = CoroutineStart.LAZY) {
                openAudioResource(driver.lifetime, driver.scope) {
                    val resource = object : AsyncCloseable { override suspend fun closeAndJoin() { closes++; driver.lifetime.retire(this) } }
                    driver.lifetime.create { resource }
                    caller.cancel()
                    resource
                }
            }
            caller.start(); runCurrent(); caller.join()
            assertTrue(caller.isCancelled); assertEquals(1, closes)
        } finally { driver.closeAndJoin() }
        assertEquals(1, closes)
    }

    @Test fun pendingResourceOpensAreBoundedAndTheirSlotsAreReusable() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono)
        try {
            val callers = List(64) { async { openAudioResource<AsyncCloseable>(driver.lifetime, driver.scope) { awaitCancellation() } } }
            runCurrent()
            assertEquals(AudioFailure.Limit, assertFailsWith<AudioException> { openAudioResource<AsyncCloseable>(driver.lifetime, driver.scope) { awaitCancellation() } }.kind)
            callers.forEach { it.cancel() }; callers.joinAll()
            val mixer = driver.openMixer(options()); mixer.closeAndJoin()
        } finally { driver.closeAndJoin() }
    }
}
