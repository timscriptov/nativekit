package com.mcal.audio

import kotlinx.coroutines.*
import kotlin.math.*
import kotlin.test.*
import com.mcal.lifecycle.*
import kotlinx.atomicfu.atomic

@OptIn(AudioHostApi::class)
internal class AudioConformance(private val outputId: String?, private val inputId: String?) {
    private fun output(queue: Int = 1024, channels: Int = 2) = AudioStreamOptions(outputId,48000,channels,2048,queue)
    private fun input(queue: Int = 128) = AudioStreamOptions(inputId,48000,1,2048,queue)
    suspend fun deviceProcessedPlaybackClock() = withTimeout(20000) {
        val runtime = AudioRuntime.open(AudioRuntimeOptions(maximumStreams = 1))
        try {
            val mixer = runtime.openMixer(AudioMixerOptions(output = output(2048), blockFrames = 128))
            val source = mixer.openChannel(PcmFormat(24000, 1), AudioMixerChannelOptions(paused = true,
                effects = listOf(PcmEffectSpec.Echo(32, dryGain = 1.0, wetGain = .5))))
            source.writeFully(FloatArray(240) { (.05 * sin(it * 2 * PI * 440 / 24000)).toFloat() })
            val before = source.playback()
            assertEquals(0, before.sourceFrames); assertEquals(240, before.pendingSourceFrames); assertFalse(before.complete)
            runtime.activate(); mixer.finish(); source.setPaused(false); mixer.drain()
            val position = source.playback()
            assertEquals(240, position.sourceFrames); assertEquals(10_000_000, position.sourceNanos)
            assertEquals(480, position.convertedFrames); assertEquals(512, position.outputFrames)
            assertEquals(0, position.pendingSourceFrames); assertEquals(0, position.pendingOutputFrames); assertTrue(position.complete)
            assertTrue(position.clockNanos >= before.clockNanos); assertTrue(position.deviceLatencyNanos >= 0)
            assertEquals(0, mixer.playbackHistoryFrames)
            runtime.closeAndJoin()
            assertEquals(AudioFailure.Closed, assertFailsWith<AudioException> { source.playback() }.kind)
            println("NATIVEKIT_AUDIO_PLAYBACK_CLOCK_DONE source=240 nanos=10000000 converted=480 output=512 complete=true closed=true")
        } finally { runtime.closeAndJoin() }
    }
    suspend fun playbackQueriesRaceRuntimeClose() = withTimeout(30000) {
        var queries = 0
        repeat(4) {
            val runtime = AudioRuntime.open(AudioRuntimeOptions(maximumStreams = 1))
            try {
                val mixer = runtime.openMixer(AudioMixerOptions(output = output(128), blockFrames = 128))
                val source = mixer.openChannel(PcmFormat(48000, 1), AudioMixerChannelOptions(queueFrames = 256))
                runtime.activate()
                coroutineScope {
                    val producer = async(Dispatchers.Default) { runCatching { val data = FloatArray(8192) { .1f }; while (true) source.writeFully(data) } }
                    val entered = List(2) { CompletableDeferred<Unit>() }
                    val counts = entered.map { ready -> async(Dispatchers.Default) {
                        var count = 0
                        try {
                            while (true) { source.playback(); mixer.stats(); count++; ready.complete(Unit); yield() }
                        } catch (error: AudioException) { assertEquals(AudioFailure.Closed, error.kind) }
                        count
                    } }
                    entered.forEach { it.await() }; runtime.closeAndJoin()
                    queries += counts.awaitAll().sum()
                    assertEquals(AudioFailure.Closed, (producer.await().exceptionOrNull() as AudioException).kind)
                }
            } finally { runtime.closeAndJoin() }
        }
        assertTrue(queries >= 8)
        println("NATIVEKIT_AUDIO_CLOCK_CLOSE_RACE_DONE attempts=4 queries=$queries closed=true")
    }
    suspend fun ownedEffectsFlushThroughTheBackend() = withTimeout(20000) {
        val runtime = AudioRuntime.open(AudioRuntimeOptions(maximumStreams = 1))
        try {
            val mixer = runtime.openMixer(AudioMixerOptions(output = output(128), blockFrames = 128, effects = listOf(
                PcmEffectSpec.Gain(20 * log10(.5)), PcmEffectSpec.Echo(16, dryGain = 1.0, wetGain = .25),
            )))
            val source = mixer.openChannel(PcmFormat(24000, 1), AudioMixerChannelOptions(paused = true,
                effects = listOf(PcmEffectSpec.Echo(32, dryGain = 1.0, wetGain = .5))))
            source.writeFully(FloatArray(64) { (.05 * sin(it * 2 * PI * 440 / 24000)).toFloat() })
            runtime.activate(); mixer.finish(); source.setPaused(false); mixer.drain()
            val sourceStats = source.stats(); val outputStats = mixer.stats()
            assertEquals(128, sourceStats.convertedOutputFrames); assertEquals(32, sourceStats.effectOutputFrames)
            assertEquals(160, sourceStats.submittedOutputFrames); assertEquals(176, outputStats.submittedFrames)
            assertTrue(outputStats.processedFrames >= 176)
            assertFalse(sourceStats.tailTruncated); assertFalse(mixer.tailTruncated)
            assertEquals(AudioMixerPhase.Finished, mixer.phase.value); assertEquals(AudioMixerChannelState.Finished, source.state.value)
            assertEquals(160, source.levels().frames); assertEquals(176, mixer.levels().frames)
            assertTrue(mixer.levels().peak.all { it > .01f && it < .1f })
            runtime.closeAndJoin()
            assertEquals(AudioMixerPhase.Closed, mixer.phase.value); assertEquals(0, mixer.bufferBytes)
            println("NATIVEKIT_OWNED_EFFECTS_DONE converted=128 source=160 output=176 phase=Finished closed=true")
        } finally { runtime.closeAndJoin() }
    }
    suspend fun mixedSourcesConvertAndDrainThroughTheBackend() = withTimeout(20000) {
        val runtime = AudioRuntime.open(AudioRuntimeOptions(maximumStreams = 1))
        try {
            val mixer = runtime.openMixer(AudioMixerOptions(output = output(), blockFrames = 128, maximumChannels = 2))
            assertEquals(PcmFormat(48000, 2), mixer.format)
            val first = mixer.openChannel(PcmFormat(24000, 1), AudioMixerChannelOptions(queueFrames = 128))
            val second = mixer.openChannel(PcmFormat(48000, 2), AudioMixerChannelOptions(queueFrames = 128))
            assertTrue(runtime.activate())
            coroutineScope {
                val a = launch {
                    first.writeFully(FloatArray(2400) { (.05 * sin(it * 2 * PI * 440 / 24000)).toFloat() })
                    first.finish()
                }
                val b = launch {
                    second.writeFully(FloatArray(9600) { (.05 * sin((it / 2) * 2 * PI * (if (it % 2 == 0) 220 else 330) / 48000)).toFloat() })
                    second.finish()
                }
                a.join(); b.join(); first.drain(); second.drain()
            }
            assertEquals(4800, first.stats().submittedOutputFrames); assertEquals(4800, second.stats().submittedOutputFrames)
            assertEquals(AudioMixerChannelState.Finished, first.state.value); assertEquals(AudioMixerChannelState.Finished, second.state.value)
            val stats = mixer.stats()
            assertTrue(stats.submittedFrames in 4800L..9600L); assertTrue(stats.processedFrames >= stats.submittedFrames)
            assertEquals(stats.submittedFrames, mixer.levels().frames)
            assertEquals(4800, first.levels().frames); assertEquals(4800, second.levels().frames)
            assertTrue(mixer.levels().peak.all { it > .01f && it < .2f })
            runtime.closeAndJoin()
            assertEquals(AudioStreamState.Closed, mixer.state.value)
            assertEquals(AudioMixerChannelState.Closed, first.state.value); assertEquals(AudioMixerChannelState.Closed, second.state.value)
            assertEquals(0, mixer.bufferBytes)
            println("NATIVEKIT_MIXER_BACKEND_DONE submitted=${stats.submittedFrames} sourceFrames=4800,4800 closed=true")
        } finally { runtime.closeAndJoin() }
    }
    suspend fun openingMixerAndParentCloseRace() = withTimeout(30000) {
        repeat(8) {
            val runtime = AudioRuntime.open(AudioRuntimeOptions(maximumStreams = 1))
            try {
                coroutineScope {
                    val opening = async { runCatching { runtime.openMixer(AudioMixerOptions(output = output(128))) } }
                    yield(); runtime.closeAndJoin()
                    val result = opening.await()
                    result.getOrNull()?.let { mixer ->
                        assertEquals(AudioStreamState.Closed, mixer.state.value); assertEquals(0, mixer.bufferBytes); mixer.closeAndJoin()
                    }
                    result.exceptionOrNull()?.let { error -> assertTrue(error is CancellationException || error is AudioException && error.kind == AudioFailure.Closed, "$error") }
                }
            } finally { runtime.closeAndJoin() }
        }
        println("NATIVEKIT_MIXER_OPEN_CLOSE_RACE_DONE attempts=8")
    }
    suspend fun ownerDestructionJoinsMixerAndBlockedProducer() = withTimeout(20000) {
        val parent = CoroutineScope(currentCoroutineContext() + SupervisorJob(currentCoroutineContext()[Job]))
        val lifecycle = Lifecycle(LifecycleState.Resumed); val owner = AudioOwner(parent, lifecycle)
        try {
            val runtime = parent.async(owner) { AudioRuntime.open() }.await()
            val mixer = runtime.openMixer(AudioMixerOptions(output = output(128), blockFrames = 128))
            val source = mixer.openChannel(PcmFormat(48000, 1), AudioMixerChannelOptions(queueFrames = 128))
            runtime.activate()
            coroutineScope {
                val entered = CompletableDeferred<Unit>()
                val producer = async {
                    val data = FloatArray(8192) { .1f }
                    runCatching { entered.complete(Unit); while (true) source.writeFully(data) }
                }
                entered.await(); delay(20)
                lifecycle.moveTo(LifecycleState.Destroyed); owner.closeAndJoin()
                assertEquals(AudioFailure.Closed, (producer.await().exceptionOrNull() as AudioException).kind)
            }
            assertEquals(AudioStreamState.Closed, mixer.state.value); assertEquals(AudioMixerChannelState.Closed, source.state.value)
            assertEquals(0, mixer.channelCount); assertEquals(0, mixer.bufferBytes)
            println("NATIVEKIT_MIXER_OWNER_DONE output=Closed channel=Closed bytes=0 producerStopped=true")
        } finally { owner.closeAndJoin(); parent.cancel(); parent.coroutineContext[Job]?.join() }
    }
    suspend fun outputAndDevices() = withTimeout(20000) {
        val runtime=AudioRuntime.open()
        try {
            assertTrue(runtime.capabilities.output)
            val before=runtime.devices();val after=runtime.devices(true)
            assertTrue(after.generation>before.generation);assertTrue(after.devices.isNotEmpty())
            val clock=runtime.nowNanos();delay(2);assertTrue(runtime.nowNanos()>clock)
            val stream=runtime.openOutput(output());assertTrue(runtime.activate())
            assertEquals(PcmFormat(48000,2),stream.format);assertEquals(1024,stream.queueFrames)
            val data=FloatArray(40000){ if(it%2==0) .1f else -.1f }
            stream.writeFully(data);stream.drain()
            val stats=stream.stats();assertEquals(20000,stats.submittedFrames);assertTrue(stats.processedFrames>=20000)
            stream.closeAndJoin();stream.closeAndJoin()
            assertEquals(AudioStreamState.Closed,stream.state.value)
            assertEquals(AudioFailure.Closed,assertFailsWith<AudioException>{stream.write(floatArrayOf(0f,0f))}.kind)
        } finally { runtime.closeAndJoin();runtime.closeAndJoin() }
    }
    suspend fun inputFramesOverflowAndSignal() = withTimeout(20000) {
        val runtime=AudioRuntime.open()
        try {
            val microphone=runtime.openInput(input())
            val speaker=runtime.openOutput(output(2048,1));runtime.activate()
            coroutineScope {
                val producer=launch {
                    var position=0L
                    while(isActive){
                        val samples=FloatArray(1024){ sin((position+it)*2.0*PI*440.0/48000.0).toFloat()*.25f }
                        speaker.writeFully(samples);position+=1024
                    }
                }
                try {
                    val buffer=FloatArray(1024)
                    var read=microphone.read(buffer);assertTrue(read.frames in 1..128)
                    var end=read.firstFrame+read.frames;var stamp=read.timestampNanos
                    delay(200)
                    read=microphone.read(buffer)
                    assertEquals(read.firstFrame-end,read.skippedFrames);assertTrue(read.skippedFrames>0)
                    assertTrue(read.timestampNanos>=stamp);end=read.firstFrame+read.frames;stamp=read.timestampNanos
                    var energy=0.0
                    repeat(40){
                        val chunk=microphone.read(buffer)
                        assertEquals(chunk.firstFrame-end,chunk.skippedFrames);assertTrue(chunk.timestampNanos>=stamp)
                        end=chunk.firstFrame+chunk.frames;stamp=chunk.timestampNanos
                        for(i in 0 until chunk.frames){assertTrue(buffer[i] in -1f..1f);energy+=abs(buffer[i].toDouble())}
                    }
                    assertTrue(energy>1.0,"No microphone/loopback signal arrived: $energy")
                    assertTrue(microphone.stats().lostFrames>0)
                } finally { producer.cancelAndJoin() }
            }
        } finally { runtime.closeAndJoin() }
    }
    suspend fun limitsAndValidation() = withTimeout(15000) {
        val runtime=AudioRuntime.open(AudioRuntimeOptions(maximumStreams=1,maximumBufferBytes=65536))
        try {
            assertEquals(AudioFailure.Limit,assertFailsWith<AudioException>{runtime.openOutput(output(4800))}.kind)
            val stream=runtime.openOutput(output(128));runtime.activate()
            assertEquals(AudioFailure.Limit,assertFailsWith<AudioException>{runtime.openOutput(output(128))}.kind)
            assertFailsWith<IllegalArgumentException>{stream.write(floatArrayOf(Float.NaN,0f))}
            assertFailsWith<IllegalArgumentException>{stream.write(floatArrayOf(0f,0f),1,1)}
            assertEquals(0,stream.stats().submittedFrames)
            assertEquals(0,stream.write(FloatArray(0)))
            stream.closeAndJoin()
            val reopened=runtime.openOutput(output(128));reopened.write(floatArrayOf(.2f,-.2f));reopened.drain();reopened.closeAndJoin()
        } finally { runtime.closeAndJoin() }
    }
    suspend fun producerCancellationAndConcurrentClose() = withTimeout(20000) {
        val runtime=AudioRuntime.open(AudioRuntimeOptions(maximumStreams=1))
        try {
            val stream=runtime.openOutput(output(128));runtime.activate()
            coroutineScope {
                val producer=launch { while(isActive) stream.writeFully(FloatArray(8192){.1f}) }
                delay(20);producer.cancelAndJoin()
            }
            stream.closeAndJoin()
            runtime.openOutput(output(128)).also { runtime.activate();it.write(floatArrayOf(.1f,.1f)) }
            coroutineScope { List(8){async(Dispatchers.Default){runtime.closeAndJoin()}}.awaitAll() }
            assertEquals(AudioFailure.Closed,assertFailsWith<AudioException>{runtime.openOutput(output())}.kind)
        } finally { runtime.closeAndJoin() }
    }
    suspend fun openingAndParentCloseRace() = withTimeout(30000) {
        repeat(8){
            val runtime=AudioRuntime.open(AudioRuntimeOptions(maximumStreams=1))
            try {
                coroutineScope {
                    val opening=async { runCatching { runtime.openOutput(output(128)) } }
                    yield();runtime.closeAndJoin()
                    val result=opening.await()
                    result.getOrNull()?.let { assertTrue(it.state.value is AudioStreamState.Closed);it.closeAndJoin() }
                    result.exceptionOrNull()?.let { assertTrue(it is CancellationException || it is AudioException && it.kind==AudioFailure.Closed,"$it") }
                }
            } finally { runtime.closeAndJoin() }
        }
    }
    suspend fun runtimeQueriesRaceClose() = withTimeout(20000) {
        repeat(5) {
            val runtime=AudioRuntime.open()
            try {
                coroutineScope {
                    val entered=List(3){CompletableDeferred<Unit>()}
                    val workers=entered.map { ready -> async(Dispatchers.Default) {
                        ready.complete(Unit)
                        try { repeat(20) { runtime.nowNanos();runtime.devices(true) } }
                        catch(error:AudioException){assertEquals(AudioFailure.Closed,error.kind)}
                    } }
                    entered.forEach { it.await() };yield();runtime.closeAndJoin();workers.awaitAll()
                }
            } finally { runtime.closeAndJoin() }
        }
    }
    suspend fun ownerClosesInputsAcrossARapidStopResume() = withTimeout(20000) {
        val parent=CoroutineScope(currentCoroutineContext()+SupervisorJob(currentCoroutineContext()[Job]))
        val lifecycle=Lifecycle(LifecycleState.Resumed);val permissions=atomic(0)
        val owner=AudioOwner(parent,lifecycle){permissions.incrementAndGet()}
        try {
            val runtime=owner.open(AudioRuntimeOptions(maximumStreams=2))
            val microphone=runtime.openInput(input())
            val speaker=runtime.openOutput(output(128));runtime.activate()
            lifecycle.moveTo(LifecycleState.Created);lifecycle.moveTo(LifecycleState.Resumed)
            // Opening immediately must wait for the previous microphone to close and
            // release its quota, even if a StateFlow collector missed the stop event.
            val reopened=runtime.openInput(input())
            assertEquals(AudioStreamState.Closed,microphone.state.value)
            assertEquals(2,permissions.value)
            speaker.write(floatArrayOf(.1f,.1f));speaker.drain()
            assertEquals(AudioStreamState.Running,speaker.state.value)
            lifecycle.moveTo(LifecycleState.Destroyed);owner.closeAndJoin()
            assertEquals(AudioStreamState.Closed,reopened.state.value)
            assertEquals(AudioStreamState.Closed,speaker.state.value)
        } finally { owner.closeAndJoin();parent.cancel();parent.coroutineContext[Job]?.join() }
    }
    suspend fun backgroundCancelsPendingPermissionWithoutRestartingInput() = withTimeout(20000) {
        val parent=CoroutineScope(currentCoroutineContext()+SupervisorJob(currentCoroutineContext()[Job]))
        val lifecycle=Lifecycle(LifecycleState.Resumed);val requested=CompletableDeferred<Unit>();val grant=CompletableDeferred<Unit>();val requests=atomic(0)
        val owner=AudioOwner(parent,lifecycle){requests.incrementAndGet();requested.complete(Unit);grant.await()}
        try {
            val runtime=owner.open()
            coroutineScope {
                val opening=async { runCatching { runtime.openInput(input()) } }
                requested.await()
                // A permission dialog can pause a still-visible activity. Do not
                // abort it until the host actually stops or is destroyed.
                lifecycle.moveTo(LifecycleState.Started);delay(10);assertFalse(opening.isCompleted)
                lifecycle.moveTo(LifecycleState.Created)
                assertTrue(opening.await().isFailure)
                lifecycle.moveTo(LifecycleState.Resumed);grant.complete(Unit);delay(20)
                assertEquals(1,requests.value,"Input restarted without an explicit request")
                runtime.openInput(input()).closeAndJoin();assertEquals(2,requests.value)
            }
        } finally { owner.closeAndJoin();parent.cancel();parent.coroutineContext[Job]?.join() }
    }
    suspend fun parentCancellationClosesInheritedAudioOwner() = withTimeout(20000) {
        val parent=CoroutineScope(currentCoroutineContext()+SupervisorJob(currentCoroutineContext()[Job]))
        val lifecycle=Lifecycle(LifecycleState.Resumed);val owner=AudioOwner(parent,lifecycle)
        try {
            val runtime=parent.async(owner){AudioRuntime.open()}.await()
            val stream=runtime.openOutput(output(128));runtime.activate()
            parent.cancel();owner.closeAndJoin();parent.coroutineContext[Job]?.join()
            assertEquals(AudioStreamState.Closed,stream.state.value)
            assertEquals(AudioFailure.Closed,assertFailsWith<AudioException>{owner.open()}.kind)
        } finally { owner.closeAndJoin();parent.cancel();parent.coroutineContext[Job]?.join() }
    }
    suspend fun windowDestructionJoinsPendingRuntimeCreation() = withTimeout(30000) {
        repeat(8) {
            val parent=CoroutineScope(currentCoroutineContext()+SupervisorJob(currentCoroutineContext()[Job]))
            val lifecycle=Lifecycle(LifecycleState.Resumed);val owner=AudioOwner(parent,lifecycle)
            try {
                coroutineScope {
                    val opening=async {runCatching {owner.open()}}
                    yield();lifecycle.moveTo(LifecycleState.Destroyed);owner.closeAndJoin()
                    val result=opening.await()
                    result.getOrNull()?.let { assertEquals(AudioFailure.Closed,assertFailsWith<AudioException>{it.openOutput(output())}.kind);it.closeAndJoin() }
                    result.exceptionOrNull()?.let { assertTrue(it is CancellationException || it is AudioException && it.kind==AudioFailure.Closed,"$it") }
                }
            } finally { owner.closeAndJoin();parent.cancel();parent.coroutineContext[Job]?.join() }
        }
    }
    suspend fun runtimeCloseCancelsItsPendingPermission() = withTimeout(20000) {
        val parent=CoroutineScope(currentCoroutineContext()+SupervisorJob(currentCoroutineContext()[Job]))
        val lifecycle=Lifecycle(LifecycleState.Resumed);val requested=CompletableDeferred<Unit>();val grant=CompletableDeferred<Unit>()
        val owner=AudioOwner(parent,lifecycle){requested.complete(Unit);grant.await()}
        try {
            val runtime=owner.open()
            coroutineScope {
                val opening=async {runCatching {runtime.openInput(input())}}
                requested.await();runtime.closeAndJoin();assertTrue(opening.await().isFailure)
                grant.complete(Unit)
                val other=owner.open();other.openInput(input()).closeAndJoin();other.closeAndJoin()
            }
        } finally { owner.closeAndJoin();parent.cancel();parent.coroutineContext[Job]?.join() }
    }
    suspend fun runtimePreparationIsLazyAndFailureDoesNotCloseWindow() = withTimeout(20000) {
        val parent=CoroutineScope(currentCoroutineContext()+SupervisorJob(currentCoroutineContext()[Job]))
        val lifecycle=Lifecycle(LifecycleState.Resumed);val preparations=atomic(0)
        val owner=AudioOwner(parent,lifecycle,prepareRuntime={
            if(preparations.incrementAndGet()==1)throw AudioException(AudioFailure.Unsupported,"Driver unavailable")
        })
        try {
            assertEquals(0,preparations.value,"Creating a window must not initialize its audio driver")
            assertEquals(AudioFailure.Unsupported,assertFailsWith<AudioException>{owner.open()}.kind)
            assertEquals(1,preparations.value);assertEquals(LifecycleState.Resumed,lifecycle.state.value)
            val runtime=owner.open();val stream=runtime.openOutput(output(128));runtime.activate()
            assertEquals(2,preparations.value)
            lifecycle.moveTo(LifecycleState.Destroyed);owner.closeAndJoin()
            assertEquals(AudioStreamState.Closed,stream.state.value)
            assertEquals(2,preparations.value)
        } finally { owner.closeAndJoin();parent.cancel();parent.coroutineContext[Job]?.join() }
    }
}
