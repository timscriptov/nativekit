@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.audio

import kotlin.js.*
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest

private external interface BrowserAudioAudit : JsAny {
    val pending: Int
    val contexts: Int
    val liveContexts: Int
    val tracks: Int
    val liveTracks: Int
    fun mode(value: String)
    fun release()
    fun restore()
}
/** Observes real browser resources; only selected OS completion/error events are delayed. */
private fun audioAudit(): BrowserAudioAudit = js("""{
    const Original=globalThis.AudioContext,media=navigator.mediaDevices,originalGet=media.getUserMedia;
    const contexts=[],tracks=[],pending=[];let mode='normal';
    globalThis.AudioContext=class extends Original {
        constructor(options){
            super(options);contexts.push(this);
            const add=this.audioWorklet.addModule.bind(this.audioWorklet);
            this.audioWorklet.addModule=(...args)=>mode==='worklet'?
                Promise.reject(new DOMException('Controlled CSP refusal','SecurityError')):add(...args);
        }
    };
    media.getUserMedia=function(constraints){
        if(mode==='deny')return Promise.reject(new DOMException('Controlled permission refusal','NotAllowedError'));
        return originalGet.call(media,constraints).then(stream=>{
            tracks.push(...stream.getTracks());
            if(mode==='hold')return new Promise(resolve=>pending.push({resolve,stream}));
            return stream;
        });
    };
    const release=()=>{for(const entry of pending.splice(0))entry.resolve(entry.stream);};
    return {get pending(){return pending.length;},get contexts(){return contexts.length;},
        get liveContexts(){return contexts.filter(c=>c.state!=='closed').length;},
        get tracks(){return tracks.length;},get liveTracks(){return tracks.filter(t=>t.readyState!=='ended').length;},
        mode(value){mode=value;},release,
        restore(){globalThis.AudioContext=Original;media.getUserMedia=originalGet;release();
            // Fixture cleanup after assertions, including a failed-test path.
            for(const t of tracks)t.stop();for(const c of contexts)if(c.state!=='closed')c.close().catch(()=>{});},
    };
}""")
private suspend fun waitAudio(condition: () -> Boolean) = withTimeout(10000) { while(!condition())delay(5) }

class BrowserAudioLifecycleTest {
    @Test fun delayedPermissionResultIsDisposedAfterParentClose()=runTest(timeout=20.seconds){withContext(Dispatchers.Default){
        val audit=audioAudit();val runtime=AudioRuntime.open(AudioRuntimeOptions(maximumStreams=1))
        try {
            audit.mode("hold")
            coroutineScope {
                val opening=async { runCatching { runtime.openInput(AudioStreamOptions(channels=1,queueFrames=128)) } }
                waitAudio { audit.pending==1 }
                runtime.closeAndJoin();opening.await()
                assertEquals(0,audit.contexts)
                audit.release()
                waitAudio { audit.liveTracks==0 }
                assertTrue(audit.tracks>0);assertEquals(0,audit.contexts)
            }
        } finally { runtime.closeAndJoin();audit.restore() }
    }}
    @Test fun failedWorkletStopsRealTracksAndClosesItsContext()=runTest(timeout=20.seconds){withContext(Dispatchers.Default){
        val audit=audioAudit();val runtime=AudioRuntime.open(AudioRuntimeOptions(maximumStreams=1))
        try {
            audit.mode("worklet")
            assertEquals(AudioFailure.Unsupported,assertFailsWith<AudioException>{runtime.openInput()}.kind)
            assertTrue(audit.tracks>0);assertEquals(0,audit.liveTracks)
            assertEquals(1,audit.contexts);assertEquals(0,audit.liveContexts)
            audit.mode("normal")
            runtime.openOutput(AudioStreamOptions(queueFrames=128)).closeAndJoin()
            assertEquals(0,audit.liveContexts)
        } finally { runtime.closeAndJoin();audit.restore() }
    }}
    @Test fun permissionFailureDoesNotConsumeAStreamSlot()=runTest(timeout=20.seconds){withContext(Dispatchers.Default){
        val audit=audioAudit();val runtime=AudioRuntime.open(AudioRuntimeOptions(maximumStreams=1))
        try {
            audit.mode("deny")
            assertEquals(AudioFailure.PermissionDenied,assertFailsWith<AudioException>{runtime.openInput()}.kind)
            assertEquals(0,audit.contexts);assertEquals(0,audit.tracks)
            audit.mode("normal")
            val output=runtime.openOutput(AudioStreamOptions(channels=1,queueFrames=128));runtime.activate()
            output.write(floatArrayOf(.1f));output.drain();output.closeAndJoin()
            assertEquals(0,audit.liveContexts)
        } finally { runtime.closeAndJoin();audit.restore() }
    }}
}
