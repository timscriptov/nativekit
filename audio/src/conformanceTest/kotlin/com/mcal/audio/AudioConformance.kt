package com.mcal.audio

import kotlinx.coroutines.*
import kotlin.math.*
import kotlin.test.*

internal class AudioConformance(private val outputId: String?, private val inputId: String?) {
    private fun output(queue: Int = 1024, channels: Int = 2) = AudioStreamOptions(outputId,48000,channels,2048,queue)
    private fun input(queue: Int = 128) = AudioStreamOptions(inputId,48000,1,2048,queue)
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
}
