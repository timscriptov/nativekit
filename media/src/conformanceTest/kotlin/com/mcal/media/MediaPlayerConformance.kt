package com.mcal.media

import com.mcal.audio.*
import com.mcal.lifecycle.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlin.math.*
import kotlin.test.*

@OptIn(AudioHostApi::class,MediaHostApi::class)
internal class MediaPlayerConformance(private val outputId: String?) {
    private fun options(paused: Boolean = true, effects: Boolean = false) = MediaAudioPlayerOptions(
        output=AudioMixerOptions(output=AudioStreamOptions(deviceId=outputId,sampleRate=48000,channels=2,queueFrames=512),blockFrames=64,
            effects=if(effects)listOf(PcmEffectSpec.Echo(16,dryGain=1.0,wetGain=.25))else emptyList()),
        source=AudioMixerChannelOptions(queueFrames=128,paused=paused,
            effects=if(effects)listOf(PcmEffectSpec.Echo(32,dryGain=1.0,wetGain=.25))else emptyList()),decodeBufferFrames=64)
    private suspend fun MediaAudioPlayer.ended() { val result = state.first { it == MediaPlayerState.Ended || it is MediaPlayerState.Failed }; if (result is MediaPlayerState.Failed) throw result.error }
    suspend fun defaultPlayerConvertsAndDrainsEffects() = withTimeout(20000) {
        val media = openMediaRuntime(MediaRuntimeOptions(maximumDecoders=1,maximumPlayers=1))
        val bytes = mediaTestWave(2400); repeat(4) { bytes[24+it] = (24000 ushr (8*it)).toByte(); bytes[28+it] = (48000 ushr (8*it)).toByte() }
        val input = MediaTestInput(bytes)
        try {
            val player = media.openAudioPlayer(input,options(effects=true))
            assertEquals(24000,player.info.format.sampleRate); assertEquals(MediaPlayerState.Paused,player.state.value)
            assertEquals(0L,player.position().sourceFrame); assertEquals(1,media.playerCount)
            player.play(); player.ended(); val end = player.position()
            assertEquals(2400L,end.sourceFrame); assertEquals(100000000L,end.timestampNanos); assertEquals(4800L,end.convertedFrames)
            assertEquals(4832L,end.outputFrames); assertEquals(0L,end.pendingFrames); assertTrue(end.complete)
            assertEquals(0,media.decoderCount); assertEquals(0,input.closed.value); assertTrue(player.outputState.value !is AudioStreamState.Closed)
            player.play(); player.ended(); assertEquals(2L,player.position().generation)
            player.closeAndJoin(); assertEquals(1,input.closed.value); assertEquals(0,media.playerCount)
        } finally { media.closeAndJoin() }
        println("MEDIA_PLAYER_DEFAULT_EFFECTS_DONE")
    }
    suspend fun pausedSeekPreservesIntentAndStartsAtTheRequestedFrame() = withTimeout(20000) {
        val media = openMediaRuntime(MediaRuntimeOptions(maximumDecoders=1)); val input = MediaTestInput(mediaTestWave(24000))
        try {
            val player = media.openAudioPlayer(input,options())
            assertEquals(12000L,player.seek(12000)); assertEquals(MediaPlayerState.Paused,player.state.value)
            val paused = player.position(); assertEquals(12000L,paused.sourceFrame); assertEquals(0L,paused.decodedFrames); assertEquals(2L,paused.generation)
            player.play(); delay(20); player.pause(); val before = player.position(); assertTrue(before.sourceFrame >= 12000)
            assertEquals(22000L,player.seek(22000)); assertEquals(MediaPlayerState.Paused,player.state.value)
            assertEquals(22000L,player.position().sourceFrame); player.play(); player.ended()
            assertEquals(24000L,player.position().sourceFrame); assertEquals(3L,player.position().generation); assertEquals(0,input.closed.value)
            player.closeAndJoin(); assertEquals(1,input.closed.value)
        } finally { media.closeAndJoin() }
        println("MEDIA_PLAYER_SEEK_DONE")
    }
    suspend fun parentCloseJoinsASourceBlockedDuringSeek() = withTimeout(20000) {
        val media = openMediaRuntime(); val input = MediaTestInput(mediaTestWave(500000))
        try {
            val player = media.openAudioPlayer(input,options()); val entered = CompletableDeferred<Unit>(); val finalizing = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            input.reading.value = {
                try { entered.complete(Unit); awaitCancellation() } finally { withContext(NonCancellable) { finalizing.complete(Unit); release.await() } }
            }
            coroutineScope {
                val seeking = async { runCatching { player.seek(450000) } }; entered.await()
                val closing = async { media.closeAndJoin() }; finalizing.await(); assertFalse(closing.isCompleted); assertEquals(0,input.closed.value)
                release.complete(Unit); closing.await(); assertTrue(seeking.await().isFailure)
            }
            assertEquals(1,input.closed.value); assertEquals(MediaPlayerState.Closed,player.state.value); assertEquals(0,media.playerCount); assertEquals(0,media.decoderCount)
        } finally { media.closeAndJoin() }
        println("MEDIA_PLAYER_PARENT_JOIN_DONE")
    }
    suspend fun windowAudioOwnerLossStopsSourceReads() = withTimeout(20000) {
        val parent = CoroutineScope(currentCoroutineContext()+SupervisorJob(currentCoroutineContext()[Job])); val lifecycle = Lifecycle(LifecycleState.Resumed)
        val owner = AudioOwner(parent,lifecycle); val media = openMediaRuntime(); val input = MediaTestInput(mediaTestWave(500000))
        try {
            val player = parent.async(owner) { media.openAudioPlayer(input,options()) }.await()
            assertEquals(500000L,player.info.totalFrames)
            val entered = CompletableDeferred<Unit>(); val stopped = CompletableDeferred<Unit>()
            input.reading.value = { try { entered.complete(Unit); awaitCancellation() } finally { stopped.complete(Unit) } }
            player.play(); entered.await()
            lifecycle.moveTo(LifecycleState.Destroyed); owner.closeAndJoin(); stopped.await()
            player.state.first { it is MediaPlayerState.Failed }; assertEquals(0,media.decoderCount)
            player.closeAndJoin(); assertEquals(1,input.closed.value)
        } finally { media.closeAndJoin(); owner.closeAndJoin(); parent.cancel(); parent.coroutineContext[Job]?.join() }
        println("MEDIA_PLAYER_AUDIO_OWNER_DONE")
    }
    suspend fun mediaOwnerInheritsWindowAudioOutsideTheWindowScope() = withTimeout(20000) {
        val parent = CoroutineScope(currentCoroutineContext()+SupervisorJob(currentCoroutineContext()[Job]))
        val lifecycle = Lifecycle(LifecycleState.Resumed)
        lateinit var audio: AudioOwner
        val owner = MediaOwner(parent,lifecycle,audio={audio})
        audio = AudioOwner(parent,lifecycle,beforeClose=owner::closeAndJoin,checkCanClose=owner::checkCloseAllowed)
        val source = MediaTestInput(mediaTestWave(500000))
        try {
            val media = withContext(owner) { openMediaRuntime() }
            assertNull(currentCoroutineContext()[AudioOwner])
            val player = media.openAudioPlayer(source,options())
            assertEquals(MediaPlayerState.Paused,player.state.value)
            val entered = CompletableDeferred<Unit>(); val finalizing = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            source.reading.value = {
                try { entered.complete(Unit); awaitCancellation() }
                finally { withContext(NonCancellable) { finalizing.complete(Unit); release.await() } }
            }
            player.play(); entered.await()
            val closing = async { audio.closeAndJoin() }; finalizing.await()
            assertFalse(closing.isCompleted); assertEquals(0,source.closed.value)
            assertTrue(player.outputState.value !is AudioStreamState.Closed)
            release.complete(Unit); closing.await()
            assertEquals(MediaPlayerState.Closed,player.state.value); assertEquals(AudioStreamState.Closed,player.outputState.value)
            assertEquals(1,source.closed.value); assertEquals(0,owner.runtimeCount); assertEquals(0,media.playerCount)
        } finally { owner.closeAndJoin(); audio.closeAndJoin(); parent.cancel(); parent.coroutineContext[Job]?.join() }
        println("MEDIA_PLAYER_WINDOW_INHERIT_DONE")
    }
    suspend fun borrowedAudioDeliversPcmToLoopback(inputId: String) = withTimeout(20000) {
        val audio = AudioRuntime.open(AudioRuntimeOptions(maximumStreams=2)); val media = openMediaRuntime()
        try {
            val monitor = audio.openInput(AudioStreamOptions(deviceId=inputId,sampleRate=48000,channels=2,queueFrames=4096))
            val player = media.openAudioPlayer(MediaTestInput(mediaTestWave(19200)),options(),audio=audio)
            coroutineScope {
                val ready = CompletableDeferred<Unit>()
                val recording = async {
                    val buffer = FloatArray(2048); var energy = 0.0; var signalFrames = 0
                    ready.complete(Unit)
                    while (signalFrames < 9600) {
                        val read = monitor.read(buffer)
                        repeat(read.frames) { frame -> val sample = abs(buffer[frame*2]); energy+=sample; if(sample>.01)signalFrames++ }
                    }
                    energy to signalFrames
                }
                ready.await(); player.play(); player.ended(); val captured = recording.await()
                assertTrue(captured.first>100 && captured.second>=9600)
            }
            player.closeAndJoin(); assertTrue(audio.nowNanos()>0); assertTrue(monitor.state.value !is AudioStreamState.Closed)
            monitor.closeAndJoin()
        } finally { media.closeAndJoin(); audio.closeAndJoin() }
        println("MEDIA_PLAYER_LOOPBACK_DONE")
    }
}
