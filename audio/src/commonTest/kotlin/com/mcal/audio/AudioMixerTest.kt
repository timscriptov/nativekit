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
        var afterWrite: (suspend () -> Unit)? = null
        var extraDeviceFrames = 0L
        var latencyNanos = 0L
        var clockNanos = 0L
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
            val hook = afterWrite; afterWrite = null; hook?.invoke()
            return count
        }
        override suspend fun drain() {
            alive(); val target = submitted; activeDrains++
            try { processed.first { it >= target }; alive() } finally { activeDrains-- }
        }
        override suspend fun stats(): AudioStats { alive(); return AudioStats(submitted, minOf(processed.value, submitted), submitted + extraDeviceFrames, 0, 0, latencyNanos, clockNanos) }
        override suspend fun closeAndJoin() {
            if (isClosed) return
            isClosed = true; closeCount++; permit.value = true; processed.value = Long.MAX_VALUE
            lease.release(); owner.lifetime.retire(this); mutableState.value = AudioStreamState.Closed
        }
    }

    @Test fun busGroupsChannelsBeforeMasterAndOwnsItsTail() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono)
        try {
            val mixer = driver.openMixer(options())
            val bus = mixer.openBus(AudioMixerBusOptions(effects = listOf(PcmEffectSpec.Echo(2, wetGain = .5))))
            val a = mixer.openChannel(mono, AudioMixerChannelOptions(paused = true), bus)
            val b = mixer.openChannel(mono, AudioMixerChannelOptions(paused = true), bus)
            a.writeFully(floatArrayOf(.2f)); b.writeFully(floatArrayOf(.4f))
            assertFailsWith<AudioException> { bus.closeAndJoin() }
            a.setPaused(false); b.setPaused(false); mixer.finish(); mixer.drain()
            assertContentEquals(floatArrayOf(.6f, 0f, .3f), driver.outputs.single().pcm.toFloatArray())
            assertEquals(1, a.playback().outputFrames)
            assertEquals(1, b.playback().outputFrames)
            a.closeAndJoin(); b.closeAndJoin(); bus.closeAndJoin(); bus.closeAndJoin()
            assertFailsWith<AudioException> { bus.setMuted(true) }
        } finally { driver.closeAndJoin() }
    }

    @Test fun effectReplacementPreservesQueuedFramesAndRejectsOversizedPendingChain() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono)
        try {
            val mixer = driver.openMixer(options(maximumBufferBytes = 65536))
            val bus = mixer.openBus()
            val source = mixer.openChannel(mono, AudioMixerChannelOptions(queueFrames = 4, paused = true), bus)
            source.writeFully(floatArrayOf(.8f, .4f))
            source.replaceEffects(listOf(PcmEffectSpec.Gain(20 * log10(.5))))
            bus.replaceEffects(listOf(PcmEffectSpec.Gain(20 * log10(.5))))
            mixer.replaceEffects(listOf(PcmEffectSpec.Gain(20 * log10(.5))))
            val before = mixer.bufferBytes
            val error = assertFailsWith<AudioException> { source.replaceEffects(listOf(PcmEffectSpec.Echo(24000))) }
            assertEquals(AudioFailure.Limit, error.kind); assertEquals(before, mixer.bufferBytes)
            source.setPaused(false); mixer.finish(); mixer.drain()
            val actual = driver.outputs.single().pcm
            assertEquals(2, actual.size); assertEquals(.1f, actual[0], .000001f); assertEquals(.05f, actual[1], .000001f)
            assertEquals(2, source.playback().sourceFrames)
        } finally { driver.closeAndJoin() }
    }

    @Test fun busCannotCrossMixerOwnershipOrAcceptRoutesAfterClose() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono)
        try {
            val mixer = driver.openMixer(options()); val other = driver.openMixer(options())
            val bus = mixer.openBus(); val source = other.openChannel(mono)
            assertFailsWith<IllegalArgumentException> { source.setBus(bus) }
            assertFailsWith<IllegalArgumentException> { other.openChannel(mono, bus = bus) }
            bus.closeAndJoin()
            assertFailsWith<AudioException> { mixer.openChannel(mono, bus = bus) }
            mixer.closeAndJoin(); assertEquals(0, mixer.bufferBytes)
        } finally { driver.closeAndJoin() }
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

    @Test fun effectSpecificationsCreateIndependentStateAndAreSnapshotted() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), stereo)
        try {
            val mixer = driver.openMixer(options())
            val specs = mutableListOf<PcmEffectSpec>(PcmEffectSpec.Echo(20, dryGain = 0.0, wetGain = 1.0))
            val a = mixer.openChannel(mono, AudioMixerChannelOptions(paused = true, effects = specs))
            val b = mixer.openChannel(mono, AudioMixerChannelOptions(paused = true, effects = specs))
            specs.clear(); specs += PcmEffectSpec.Gain(-20.0)
            a.writeFully(floatArrayOf(.25f)); b.writeFully(floatArrayOf(0f))
            a.finish(); b.finish(); a.setPaused(false); b.setPaused(false); a.drain(); b.drain()
            val expected = FloatArray(42); expected[40] = .25f; expected[41] = .25f
            assertContentEquals(expected, driver.outputs.single().pcm.toFloatArray())
            assertEquals(1, a.stats().convertedOutputFrames); assertEquals(20, a.stats().effectOutputFrames)
            assertEquals(21, a.stats().submittedOutputFrames); assertEquals(0, b.stats().effectOutputFrames)
            assertFalse(a.stats().tailTruncated)
            mixer.finish(); mixer.drain(); assertEquals(AudioMixerPhase.Finished, mixer.phase.value)
        } finally { driver.closeAndJoin() }
    }

    @Test fun channelFadersApplyToFutureEffectTailBlocks() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono).also { it.allowWrites = false }
        try {
            val mixer = driver.openMixer(options())
            val source = mixer.openChannel(mono, AudioMixerChannelOptions(effects = listOf(
                PcmEffectSpec.Echo(20, dryGain = 1.0, wetGain = 1.0), PcmEffectSpec.Gain(20 * log10(.5)),
            )))
            source.writeFully(floatArrayOf(.8f)); source.finish(); runCurrent()
            assertEquals(16, source.stats().renderedOutputFrames)
            source.setGainDb(20 * log10(.5))
            driver.outputs.single().permit.value = true; source.drain()
            val expected = FloatArray(21); expected[0] = .4f; expected[20] = .2f
            assertContentEquals(expected, driver.outputs.single().pcm.toFloatArray())
        } finally { driver.closeAndJoin() }
    }

    @Test fun aFinishedSourceDrainsItsTailAndThenTheOsQueue() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono).also { it.allowWrites = false; it.autoProcess = false }
        try {
            val mixer = driver.openMixer(options())
            val source = mixer.openChannel(mono, AudioMixerChannelOptions(effects = listOf(PcmEffectSpec.Echo(8, dryGain = 0.0, wetGain = 1.0))))
            source.writeFully(floatArrayOf(.3f)); source.finish()
            val draining = async { source.drain() }; runCurrent()
            assertEquals(1, source.stats().convertedOutputFrames); assertEquals(9, source.stats().renderedOutputFrames)
            assertEquals(0, source.stats().submittedOutputFrames); assertFalse(draining.isCompleted)
            val output = driver.outputs.single(); output.permit.value = true; runCurrent()
            assertEquals(AudioMixerChannelState.Finished, source.state.value); assertFalse(draining.isCompleted)
            output.advance(1); runCurrent(); assertFalse(draining.isCompleted)
            output.advance(); draining.await()
            assertEquals(8, source.stats().effectOutputFrames); assertEquals(.3f, output.pcm.last())
        } finally { driver.closeAndJoin() }
    }

    @Test fun liveDrainUsesConvertedInputFencesAfterEarlierEffectGaps() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono)
        try {
            val mixer = driver.openMixer(options())
            val source = mixer.openChannel(mono, AudioMixerChannelOptions(paused = true, effects = listOf(PcmEffectSpec.Echo(8, dryGain = 0.0, wetGain = 1.0))))
            val advancing = mixer.openChannel(mono, AudioMixerChannelOptions(paused = true))
            source.writeFully(floatArrayOf(.2f)); advancing.writeFully(FloatArray(16))
            source.setPaused(false); advancing.setPaused(false); runCurrent(); advancing.finish()
            assertEquals(9, source.stats().submittedOutputFrames); assertEquals(1, source.stats().convertedOutputFrames)
            source.setPaused(true); source.writeFully(floatArrayOf(.3f))
            val draining = async { source.drain() }; runCurrent()
            assertFalse(draining.isCompleted, "Old tail frames must not satisfy a newer input fence")
            source.setPaused(false); draining.await(); source.finish(); source.drain()
            assertEquals(2, source.stats().convertedOutputFrames); assertEquals(16, source.stats().effectOutputFrames)
            assertEquals(18, source.stats().submittedOutputFrames)
        } finally { driver.closeAndJoin() }
    }

    @Test fun mixerFinishIncludesSourceAndMasterTailsBeforeOsDrain() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono).also { it.autoProcess = false }
        try {
            val mixer = driver.openMixer(options().copy(effects = listOf(PcmEffectSpec.Echo(5, dryGain = 0.0, wetGain = 1.0))))
            val source = mixer.openChannel(mono, AudioMixerChannelOptions(paused = true, effects = listOf(PcmEffectSpec.Echo(3, dryGain = 0.0, wetGain = 1.0))))
            source.writeFully(floatArrayOf(.5f)); source.setPaused(false); mixer.finish()
            assertEquals(AudioMixerPhase.Finishing, mixer.phase.value)
            val draining = async { mixer.drain() }; runCurrent()
            assertEquals(AudioMixerPhase.Finished, mixer.phase.value); assertFalse(draining.isCompleted)
            assertEquals(4, source.stats().submittedOutputFrames); assertEquals(9, driver.outputs.single().submitted)
            val expected = FloatArray(9); expected[8] = .5f
            assertContentEquals(expected, driver.outputs.single().pcm.toFloatArray())
            driver.outputs.single().advance(); draining.await(); mixer.finish()
            assertEquals(AudioFailure.InvalidInput, assertFailsWith<AudioException> { mixer.openChannel(mono) }.kind)
            assertEquals(AudioFailure.InvalidInput, assertFailsWith<AudioException> { source.write(floatArrayOf(.1f)) }.kind)
            mixer.closeAndJoin(); assertEquals(AudioMixerPhase.Closed, mixer.phase.value)
        } finally { driver.closeAndJoin() }
    }

    @Test fun effectTailLengthAndSignalDoNotDependOnBlockSize() = runTest {
        suspend fun render(block: Int): FloatArray {
            val driver = Driver(StandardTestDispatcher(testScheduler), mono)
            try {
                val mixer = driver.openMixer(options().copy(blockFrames = block))
                val source = mixer.openChannel(mono, AudioMixerChannelOptions(paused = true, effects = listOf(
                    PcmEffectSpec.Echo(11, feedback = .5, dryGain = 0.0, wetGain = 1.0),
                    PcmEffectSpec.Biquad(PcmBiquadSettings(PcmBiquadType.LowPass, 8000.0)),
                )))
                source.writeFully(floatArrayOf(.25f, 0f, 0f, 0f, 0f, -.1f, 0f)); source.finish(); source.setPaused(false); source.drain()
                assertFalse(source.stats().tailTruncated); assertTrue(source.stats().effectOutputFrames > 11)
                return driver.outputs.single().pcm.toFloatArray()
            } finally { driver.closeAndJoin() }
        }
        assertContentEquals(render(16), render(256))
    }

    @Test fun boundedTailFadesToSilenceAndReportsTruncation() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono)
        try {
            val mixer = driver.openMixer(options())
            val source = mixer.openChannel(mono, AudioMixerChannelOptions(paused = true, maximumTailMillis = 1,
                effects = listOf(PcmEffectSpec.Echo(1, feedback = .99, dryGain = 0.0, wetGain = 1.0))))
            source.writeFully(floatArrayOf(1f)); source.finish(); source.setPaused(false); source.drain()
            assertEquals(48, source.stats().effectOutputFrames); assertEquals(49, source.stats().submittedOutputFrames)
            assertTrue(source.stats().tailTruncated); assertFalse(mixer.tailTruncated)
            val signal = driver.outputs.single().pcm
            assertEquals(0f, signal.last()); assertTrue(signal.all { it.isFinite() && abs(it) <= 1 })
            assertTrue(signal[1] > .9f)
        } finally { driver.closeAndJoin() }
    }

    @Test fun aZeroTailBudgetPreservesNormalInputAcrossBlocks() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono)
        try {
            val mixer = driver.openMixer(options())
            val source = mixer.openChannel(mono, AudioMixerChannelOptions(paused = true, maximumTailMillis = 0,
                effects = listOf(PcmEffectSpec.Echo(2, dryGain = 1.0, wetGain = 1.0))))
            source.writeFully(FloatArray(100) { .2f }); source.finish(); source.setPaused(false); source.drain()
            val signal = driver.outputs.single().pcm
            assertEquals(100, signal.size); assertEquals(.2f, signal[0]); assertEquals(.2f, signal[1])
            for (index in 2 until 100) assertEquals(.4f, signal[index])
            assertEquals(0, source.stats().effectOutputFrames); assertTrue(source.stats().tailTruncated)
        } finally { driver.closeAndJoin() }
    }

    @Test fun effectStorageAndInvalidFormatsDoNotLeakQuotas() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono, AudioRuntimeOptions(maximumStreams = 1, maximumBufferBytes = 65536))
        try {
            assertEquals(AudioFailure.Limit, assertFailsWith<AudioException> {
                driver.openMixer(options().copy(effects = listOf(PcmEffectSpec.Echo(20000))))
            }.kind)
            assertTrue(driver.outputs.single().isClosed)
            val mixer = driver.openMixer(options(maximumChannels = 1)); val baseline = mixer.bufferBytes
            assertEquals(AudioFailure.Limit, assertFailsWith<AudioException> { mixer.openChannel(mono, AudioMixerChannelOptions(effects = listOf(PcmEffectSpec.Echo(20000)))) }.kind)
            assertEquals(AudioFailure.Unsupported, assertFailsWith<AudioException> { mixer.openChannel(mono, AudioMixerChannelOptions(effects = listOf(PcmEffectSpec.StereoBalance(0.0)))) }.kind)
            assertFailsWith<IllegalArgumentException> { mixer.openChannel(mono, AudioMixerChannelOptions(effects = listOf(PcmEffectSpec.Biquad(PcmBiquadSettings(PcmBiquadType.LowPass, 24000.0))))) }
            val expanded = mutableListOf<PcmEffectSpec>()
            val request = AudioMixerChannelOptions(effects = expanded)
            repeat(33) { expanded += PcmEffectSpec.Gain(0.0) }
            assertFailsWith<IllegalArgumentException> { mixer.openChannel(mono, request) }
            assertEquals(baseline, mixer.bufferBytes); assertEquals(0, mixer.channelCount)
            repeat(10) {
                val source = mixer.openChannel(mono, AudioMixerChannelOptions(effects = listOf(PcmEffectSpec.Echo(4))))
                assertTrue(mixer.bufferBytes > baseline); source.closeAndJoin(); assertEquals(baseline, mixer.bufferBytes)
            }
        } finally { driver.closeAndJoin() }
    }

    @Test fun mixerFinishRejectsInputButAllowsPausedSourcesToResume() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono)
        try {
            val mixer = driver.openMixer(options())
            val source = mixer.openChannel(mono, AudioMixerChannelOptions(paused = true, effects = listOf(PcmEffectSpec.Echo(2, dryGain = 0.0, wetGain = 1.0))))
            source.writeFully(floatArrayOf(.1f, .2f, .3f)); mixer.finish()
            val draining = async { mixer.drain() }; runCurrent()
            assertFalse(draining.isCompleted); assertEquals(AudioMixerPhase.Finishing, mixer.phase.value)
            assertEquals(AudioFailure.InvalidInput, assertFailsWith<AudioException> { source.write(floatArrayOf(.1f)) }.kind)
            source.setPaused(false); draining.await()
            assertContentEquals(floatArrayOf(0f, 0f, .1f, .2f, .3f), driver.outputs.single().pcm.toFloatArray())
            assertEquals(AudioMixerPhase.Finished, mixer.phase.value)
        } finally { driver.closeAndJoin() }
    }

    @Test fun emptyMixerCanFinishWithoutSubmittingSilence() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono)
        try {
            val mixer = driver.openMixer(options().copy(effects = listOf(PcmEffectSpec.Echo(10))))
            mixer.finish(); mixer.drain()
            assertEquals(AudioMixerPhase.Finished, mixer.phase.value)
            assertEquals(0, driver.outputs.single().submitted); assertFalse(mixer.tailTruncated)
        } finally { driver.closeAndJoin() }
    }

    @Test fun closeDuringAnEffectTailWakesBothDrainsAndReclaimsStorage() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono, AudioRuntimeOptions(maximumStreams = 1)).also { it.allowWrites = false }
        try {
            val mixer = driver.openMixer(options().copy(effects = listOf(PcmEffectSpec.Echo(200))))
            val source = mixer.openChannel(mono, AudioMixerChannelOptions(effects = listOf(PcmEffectSpec.Echo(200))))
            source.writeFully(floatArrayOf(.2f)); mixer.finish()
            val a = async { runCatching { source.drain() } }; val b = async { runCatching { mixer.drain() } }; runCurrent()
            assertFalse(a.isCompleted); assertFalse(b.isCompleted)
            mixer.closeAndJoin(); runCurrent()
            assertEquals(AudioFailure.Closed, (a.await().exceptionOrNull() as AudioException).kind)
            assertEquals(AudioFailure.Closed, (b.await().exceptionOrNull() as AudioException).kind)
            assertEquals(0, mixer.bufferBytes); assertEquals(AudioMixerPhase.Closed, mixer.phase.value)
            driver.openMixer(options()).closeAndJoin()
        } finally { driver.closeAndJoin() }
    }

    @Test fun balanceAndLimiterSpecificationsFollowTheirDeclaredOrder() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), stereo)
        try {
            val master = mutableListOf<PcmEffectSpec>(PcmEffectSpec.Gain(20 * log10(.5)))
            val mixer = driver.openMixer(options().copy(effects = master))
            master.clear(); master += PcmEffectSpec.Gain(20.0)
            val source = mixer.openChannel(mono, AudioMixerChannelOptions(paused = true, effects = listOf(
                PcmEffectSpec.Gain(20 * log10(2.0)), PcmEffectSpec.StereoBalance(.5), PcmEffectSpec.Limiter(.4f),
            )))
            source.writeFully(floatArrayOf(.8f)); mixer.finish(); source.setPaused(false); mixer.drain()
            assertContentEquals(floatArrayOf(.1f, .2f), driver.outputs.single().pcm.toFloatArray())
            assertEquals(0, source.stats().effectOutputFrames)
        } finally { driver.closeAndJoin() }
    }

    @Test fun effectDescriptionsRejectInvalidParameters() {
        assertFailsWith<IllegalArgumentException> { PcmEffectSpec.Gain(Double.NaN) }
        assertFailsWith<IllegalArgumentException> { PcmEffectSpec.StereoBalance(2.0) }
        assertFailsWith<IllegalArgumentException> { PcmEffectSpec.Echo(0) }
        assertFailsWith<IllegalArgumentException> { PcmEffectSpec.Echo(1, feedback = 1.0) }
        assertFailsWith<IllegalArgumentException> { PcmEffectSpec.Echo(1, wetGain = Double.POSITIVE_INFINITY) }
        assertFailsWith<IllegalArgumentException> { PcmEffectSpec.Limiter(0f) }
        assertFailsWith<IllegalArgumentException> { PcmEffectSpec.Limiter(releaseMillis = Double.NaN) }
        assertFailsWith<IllegalArgumentException> { options().copy(maximumTailMillis = -1) }
        assertFailsWith<IllegalArgumentException> { AudioMixerChannelOptions(maximumTailMillis = 60001) }
    }

    @Test fun producerChunkSizesDoNotInsertGapsIntoLiveEffectChains() = runTest {
        suspend fun render(queue: Int): FloatArray {
            val driver = Driver(StandardTestDispatcher(testScheduler), mono)
            try {
                val mixer = driver.openMixer(options().copy(effects = listOf(PcmEffectSpec.Echo(5, dryGain = 1.0, wetGain = .5))))
                val source = mixer.openChannel(mono, AudioMixerChannelOptions(queueFrames = queue, maximumTailMillis = 0,
                    effects = listOf(PcmEffectSpec.Echo(2, dryGain = 1.0, wetGain = 1.0))))
                source.writeFully(FloatArray(100) { .2f }); mixer.finish(); mixer.drain()
                assertEquals(100, source.stats().convertedOutputFrames)
                assertEquals(100, source.stats().submittedOutputFrames)
                assertEquals(105, driver.outputs.single().submitted)
                return driver.outputs.single().pcm.toFloatArray()
            } finally { driver.closeAndJoin() }
        }
        assertContentEquals(render(128), render(1))
    }

    @Test fun playbackDoesNotAdvanceWhenOnlySubmissionOrDeviceSilenceAdvances() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono).also { it.autoProcess = false }
        try {
            val mixer = driver.openMixer(options()); val source = mixer.openChannel(mono)
            source.writeFully(FloatArray(20) { .1f }); source.finish(); runCurrent()
            val output = driver.outputs.single(); output.extraDeviceFrames = 10000; output.latencyNanos = 123456; output.clockNanos = 999999
            assertEquals(AudioMixerChannelState.Finished, source.state.value)
            val queued = source.playback()
            assertEquals(0, queued.sourceFrames); assertEquals(0, queued.outputFrames)
            assertEquals(20, queued.pendingSourceFrames); assertEquals(20, queued.pendingOutputFrames); assertFalse(queued.complete)
            assertEquals(123456, queued.deviceLatencyNanos); assertEquals(999999, queued.clockNanos)
            output.advance(8)
            val prefix = source.playback()
            assertEquals(8, prefix.sourceFrames); assertEquals(8, prefix.convertedFrames); assertEquals(8, prefix.outputFrames)
            assertEquals(166666, prefix.sourceNanos); assertEquals(12, prefix.pendingSourceFrames)
            output.advance(4) // A stale device snapshot must not rewind the position.
            assertEquals(8, source.playback().sourceFrames)
            output.advance(); source.drain()
            val final = source.playback()
            assertEquals(20, final.sourceFrames); assertEquals(0, final.pendingSourceFrames); assertEquals(0, final.pendingOutputFrames)
            assertTrue(final.complete); assertEquals(0, mixer.playbackHistoryFrames)
        } finally { driver.closeAndJoin() }
    }

    @Test fun playbackMapsPartialDeviceWritesBeforeTheWholeBlockIsSubmitted() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono).also { it.autoProcess = false }
        try {
            val mixer = driver.openMixer(options()); val source = mixer.openChannel(mono, AudioMixerChannelOptions(paused = true))
            val output = driver.outputs.single(); output.afterWrite = { output.permit.value = false }
            source.writeFully(FloatArray(16) { .1f }); source.finish(); source.setPaused(false); runCurrent()
            assertEquals(7, source.stats().submittedOutputFrames); assertEquals(16, source.stats().renderedOutputFrames)
            output.advance(3)
            val partial = source.playback()
            assertEquals(3, partial.sourceFrames); assertEquals(3, partial.outputFrames); assertFalse(partial.complete)
            output.permit.value = true; runCurrent()
            assertEquals(16, source.stats().submittedOutputFrames); assertEquals(3, source.playback().outputFrames)
            output.advance(); source.drain(); assertTrue(source.playback().complete)
        } finally { driver.closeAndJoin() }
    }

    @Test fun deviceProgressBeforeWritePublicationIsReconciledWithoutLosingFrames() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono)
        try {
            val mixer = driver.openMixer(options()); val source = mixer.openChannel(mono, AudioMixerChannelOptions(paused = true))
            val output = driver.outputs.single()
            var observed = -1L
            output.afterWrite = { observed = source.playback().outputFrames }
            source.writeFully(FloatArray(14) { .2f }); source.finish(); source.setPaused(false); source.drain()
            assertEquals(0, observed)
            val position = source.playback()
            assertEquals(14, position.sourceFrames); assertEquals(14, position.outputFrames); assertTrue(position.complete)
        } finally { driver.closeAndJoin() }
    }

    @Test fun playbackMapsRationalSampleRatesAndClampsTheFinalInputFrame() = runTest {
        for ((inputRate, outputRate, frames) in listOf(Triple(8000, 48000, 7), Triple(48000, 8000, 97), Triple(44100, 48000, 97))) {
            val outputFormat = PcmFormat(outputRate, 1)
            val driver = Driver(StandardTestDispatcher(testScheduler), outputFormat).also { it.autoProcess = false }
            try {
                val mixer = driver.openMixer(options())
                val source = mixer.openChannel(PcmFormat(inputRate, 1), AudioMixerChannelOptions(paused = true))
                source.writeFully(FloatArray(frames) { .1f }); source.finish(); source.setPaused(false); runCurrent()
                val output = driver.outputs.single()
                assertEquals(0, source.playback().sourceFrames)
                for (prefix in listOf(1L, 3L, 6L)) {
                    output.advance(prefix)
                    assertEquals(minOf(frames.toLong(), prefix * inputRate / outputRate), source.playback().sourceFrames)
                }
                output.advance(); source.drain()
                val position = source.playback()
                assertEquals(frames.toLong(), position.sourceFrames)
                assertEquals(frames.toLong() * 1_000_000_000 / inputRate, position.sourceNanos)
                assertEquals(output.submitted, position.convertedFrames); assertTrue(position.complete)
            } finally { driver.closeAndJoin() }
        }
    }

    @Test fun playbackSeparatesEffectFramesFromInputPositionAndCompletion() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono).also { it.autoProcess = false }
        try {
            val mixer = driver.openMixer(options())
            val source = mixer.openChannel(mono, AudioMixerChannelOptions(effects = listOf(PcmEffectSpec.Echo(8, dryGain = 0.0, wetGain = 1.0))))
            source.writeFully(floatArrayOf(.2f)); source.finish(); runCurrent()
            val output = driver.outputs.single(); assertEquals(9, output.submitted)
            output.advance(1)
            val input = source.playback()
            assertEquals(1, input.sourceFrames); assertEquals(1, input.convertedFrames); assertEquals(1, input.outputFrames)
            assertEquals(0, input.pendingSourceFrames); assertEquals(8, input.pendingOutputFrames); assertFalse(input.complete)
            output.advance(5)
            val tail = source.playback()
            assertEquals(1, tail.sourceFrames); assertEquals(1, tail.convertedFrames); assertEquals(5, tail.outputFrames)
            output.advance(); source.drain(); assertTrue(source.playback().complete)
        } finally { driver.closeAndJoin() }
    }

    @Test fun playbackHandlesPauseAndOtherSourcesWithoutAdvancingIdleContent() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono).also { it.autoProcess = false }
        try {
            val mixer = driver.openMixer(options()); val a = mixer.openChannel(mono)
            a.writeFully(FloatArray(4) { .1f }); runCurrent(); a.setPaused(true)
            val b = mixer.openChannel(mono); b.writeFully(FloatArray(6) { .2f }); b.finish(); runCurrent()
            val output = driver.outputs.single(); assertEquals(10, output.submitted)
            output.advance(2); assertEquals(2, a.playback().sourceFrames)
            output.advance(10)
            assertEquals(4, a.playback().sourceFrames); assertEquals(6, b.playback().sourceFrames); assertFalse(a.playback().complete)
            a.writeFully(floatArrayOf(.3f, .4f)); a.finish(); a.setPaused(false); runCurrent()
            output.advance(11); assertEquals(5, a.playback().sourceFrames); assertEquals(6, b.playback().sourceFrames)
            output.advance(); a.drain(); assertEquals(6, a.playback().sourceFrames); assertTrue(a.playback().complete)
        } finally { driver.closeAndJoin() }
    }

    @Test fun closingASourceClearsItsPendingClockBitsBeforeSlotReuse() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono).also { it.autoProcess = false }
        try {
            val mixer = driver.openMixer(options(maximumChannels = 1))
            val old = mixer.openChannel(mono); old.writeFully(FloatArray(3)); old.finish(); runCurrent(); old.closeAndJoin()
            val next = mixer.openChannel(mono); next.writeFully(FloatArray(2)); next.finish(); runCurrent()
            val output = driver.outputs.single(); output.advance(3)
            assertEquals(0, next.playback().sourceFrames); assertFalse(next.playback().complete)
            output.advance(4); assertEquals(1, next.playback().sourceFrames)
            output.advance(); next.drain(); assertEquals(2, next.playback().sourceFrames); assertTrue(next.playback().complete)
        } finally { driver.closeAndJoin() }
    }

    @Test fun playbackSupportsAll64SlotsIncludingTheSignBit() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono).also { it.autoProcess = false }
        try {
            val mixer = driver.openMixer(options(maximumChannels = 64))
            val sources = List(64) { mixer.openChannel(mono, AudioMixerChannelOptions(queueFrames = 1, paused = true)) }
            for (source in sources) source.writeFully(floatArrayOf(.01f))
            mixer.finish(); sources.forEach { it.setPaused(false) }; runCurrent()
            assertEquals(1, driver.outputs.single().submitted)
            driver.outputs.single().advance(); mixer.drain()
            for (source in sources) { assertEquals(1, source.playback().sourceFrames); assertTrue(source.playback().complete) }
        } finally { driver.closeAndJoin() }
    }

    @Test fun playbackHistoryIsBoundedAndAppliesBackpressureInsteadOfDroppingMappings() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono).also { it.autoProcess = false }
        try {
            val mixer = driver.openMixer(options()); val source = mixer.openChannel(mono, AudioMixerChannelOptions(queueFrames = 256))
            val producer = async { source.writeFully(FloatArray(1000) { .1f }); source.finish() }
            runCurrent()
            assertEquals(145, mixer.playbackHistoryFrames); assertEquals(145, driver.outputs.single().submitted)
            assertFalse(producer.isCompleted); assertEquals(0, source.playback().sourceFrames)
            repeat(20) {
                driver.outputs.single().advance(); source.playback(); advanceTimeBy(1); runCurrent()
                assertTrue(mixer.playbackHistoryFrames <= 145)
            }
            assertTrue(producer.isCompleted); producer.await()
            driver.outputs.single().advance(); source.drain()
            assertEquals(1000, source.playback().sourceFrames); assertTrue(source.playback().complete)
            assertEquals(0, mixer.playbackHistoryFrames)
        } finally { driver.closeAndJoin() }
    }

    @Test fun playbackQueriesAfterCloseFailAndLargeTimeConversionsDoNotOverflow() = runTest {
        val driver = Driver(StandardTestDispatcher(testScheduler), mono)
        val mixer = driver.openMixer(options()); val source = mixer.openChannel(mono)
        source.writeFully(floatArrayOf(.1f)); source.finish(); source.drain()
        val snapshot = source.playback(); driver.closeAndJoin()
        assertTrue(snapshot.complete)
        assertEquals(AudioFailure.Closed, assertFailsWith<AudioException> { source.playback() }.kind)
        assertEquals(Long.MAX_VALUE, playbackSourceFrames(Long.MAX_VALUE, 384000, 8000, Long.MAX_VALUE))
        assertEquals(Long.MAX_VALUE, audioFrameNanos(Long.MAX_VALUE, 384000))
        assertEquals(1_000_000_000, audioFrameNanos(44100, 44100))
    }
}
