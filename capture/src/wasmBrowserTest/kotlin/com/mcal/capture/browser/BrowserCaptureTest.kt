@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, com.mcal.capture.browser.BrowserCaptureHostApi::class)
package com.mcal.capture.browser

import com.mcal.capture.*
import com.mcal.io.*
import com.mcal.lifecycle.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.js.*
import kotlin.test.*

private fun mountCapture(): String = js("""{
    const root=document.createElement('div');root.id='capture-test-'+crypto.randomUUID();document.body.appendChild(root);return root.id;
}""")
private fun removeCapture(id: String): Unit = js("{document.getElementById(id)?.remove();}")
private fun waitBrowser(ms: Int): Promise<JsAny?> = js("new Promise(resolve=>setTimeout(()=>resolve(null),ms))")
private external interface PermissionFixture : JsAny { val called: Promise<JsAny?>; val ended: Boolean; fun deliver(); fun restore() }
private fun delayedPermission(): PermissionFixture = js("""{
    const target=navigator.mediaDevices,descriptor=Object.getOwnPropertyDescriptor(target,'getUserMedia');
    let deliver,called,track;const entered=new Promise(resolve=>{called=resolve;});
    Object.defineProperty(target,'getUserMedia',{configurable:true,value:()=>{called(null);return new Promise(resolve=>{deliver=resolve;});}});
    return {called:entered,get ended(){return track?.readyState==='ended';},deliver(){
            const canvas=document.createElement('canvas');canvas.width=2;canvas.height=2;
            const stream=canvas.captureStream(10);track=stream.getVideoTracks()[0];deliver(stream);},
        restore(){if(descriptor)Object.defineProperty(target,'getUserMedia',descriptor);else delete target.getUserMedia;track?.stop();}};
}""")
private external interface Restorable : JsAny { fun restore() }
private external interface TrackObserver : Restorable { val live: Int; val requests: Int }
private fun observeTracks(): TrackObserver = js("""{
    const target=navigator.mediaDevices,original=target.getUserMedia,descriptor=Object.getOwnPropertyDescriptor(target,'getUserMedia');
    const tracks=[];let requests=0;
    Object.defineProperty(target,'getUserMedia',{configurable:true,value:constraints=>{
        requests++;return original.call(target,constraints).then(stream=>{tracks.push(...stream.getTracks());return stream;});}});
    return {get live(){return tracks.filter(track=>track.readyState==='live').length;},get requests(){return requests;},
        restore(){if(descriptor)Object.defineProperty(target,'getUserMedia',descriptor);else delete target.getUserMedia;tracks.forEach(track=>track.stop());}};
}""")
private fun denyMicrophone(): Restorable = js("""{
    const target=navigator.mediaDevices,original=target.getUserMedia,descriptor=Object.getOwnPropertyDescriptor(target,'getUserMedia');
    Object.defineProperty(target,'getUserMedia',{configurable:true,value:constraints=>constraints.audio?
        Promise.reject(new DOMException('Denied by test','NotAllowedError')):original.call(target,constraints)});
    return {restore(){if(descriptor)Object.defineProperty(target,'getUserMedia',descriptor);else delete target.getUserMedia;}};
}""")
private fun oversizedEncoder(): Restorable = js("""{
    const original=globalThis.MediaRecorder;
    class Recorder{
        static isTypeSupported(type){return original.isTypeSupported(type);}
        constructor(){this.state='inactive';}
        start(){this.state='recording';queueMicrotask(()=>{this.onstart?.();this.ondataavailable?.({data:new Blob([new Uint8Array(8*1024*1024+1)])});});}
        stop(){this.state='inactive';queueMicrotask(()=>this.onstop?.());}
        pause(){this.state='paused';}resume(){this.state='recording';}
    }
    globalThis.MediaRecorder=Recorder;return {restore(){globalThis.MediaRecorder=original;}};
}""")
private fun decodedAudioSeconds(app: String, path: String): Promise<JsNumber> = js("""(async()=>{
    const root=await (await (await navigator.storage.getDirectory()).getDirectoryHandle('nativekit')).getDirectoryHandle(app);
    const file=await (await root.getFileHandle(path)).getFile();if(file.size>4*1024*1024)throw new Error('Test clip is too large');
    const context=new AudioContext();try{return (await context.decodeAudioData(await file.arrayBuffer())).duration;}finally{await context.close();}
})()""")
private fun decodedVideoWidth(app: String, path: String): Promise<JsNumber> = js("""(async()=>{
    const root=await (await (await navigator.storage.getDirectory()).getDirectoryHandle('nativekit')).getDirectoryHandle(app);
    const file=await (await root.getFileHandle(path)).getFile();if(file.size>4*1024*1024)throw new Error('Test clip is too large');
    const video=document.createElement('video'),url=URL.createObjectURL(file);video.muted=true;video.playsInline=true;
    try{return await new Promise((resolve,reject)=>{
        const timer=setTimeout(()=>reject(new Error('Recorded video cannot be decoded')),5000);
        video.onloadeddata=()=>{clearTimeout(timer);resolve(video.videoWidth);};video.onerror=()=>{clearTimeout(timer);reject(new Error('Recorded video is invalid'));};video.src=url;video.load();
    });}finally{video.removeAttribute('src');video.load();URL.revokeObjectURL(url);}
})()""")

class BrowserCaptureTest {
    private val app = "com.example.nativekit-capture-browser-tests"
    private suspend fun withDevices(block: suspend (BrowserCaptureFactory, CaptureProvider, CoroutineScope) -> Unit) = coroutineScope {
        val mount = mountCapture()
        val factory = BrowserCaptureFactory(mount, this)
        val provider = CaptureProvider(factory)
        factory.setActive(true)
        try { withTimeout(20_000) { block(factory, provider, this@coroutineScope) } }
        finally { withContext(NonCancellable) { factory.dispose(); provider.unbindAll(); removeCapture(mount) } }
    }
    @Test fun cameraFramesAndJpegUseTheCommonProviderWithoutAnImageAdapter() = runTest {
        withContext(Dispatchers.Default) { withDevices { factory, provider, owner ->
            assertTrue(factory.captureCapabilities.photo)
            val session = provider.bindToLifecycle(owner, Lifecycle(LifecycleState.Resumed),
                CaptureConfiguration(setOf(CaptureUseCase.Preview, CaptureUseCase.ImageCapture), rearCamera = false))
            val frame = session.frames.first { it != null }!!
            val latest = checkNotNull(factory.frame(checkNotNull(frame.resource)))
            assertEquals(frame.resource, latest.resource); assertTrue(latest.serial >= frame.serial)
            val original = frame.rgba.copyOf()
            val jpeg = session.takePhoto()
            assertTrue(jpeg.size > 100); assertEquals(255, jpeg[0].toInt() and 255); assertEquals(216, jpeg[1].toInt() and 255)
            assertTrue(original.contentEquals(frame.rgba), "JPEG encoding changed an owned source frame")
            session.shutdown(); assertNull(factory.frame(frame.resource!!))
        } }
    }
    @Test fun cancelledPermissionStopsAStreamThatArrivesAfterShutdown() = runTest {
        withContext(Dispatchers.Default) { withDevices { _, provider, owner ->
            val fixture = delayedPermission()
            try {
                val session = provider.bindToLifecycle(owner, Lifecycle(LifecycleState.Resumed),
                    CaptureConfiguration(setOf(CaptureUseCase.Preview)))
                fixture.called.await(); session.shutdown()
                assertEquals(CapturePhase.Closed, session.state.value.phase)
                fixture.deliver(); waitBrowser(50).await(); assertTrue(fixture.ended)
            } finally { fixture.restore() }
        } }
    }
    @Test fun denyingMicrophoneKeepsTheExistingPreviewUsable() = runTest {
        withContext(Dispatchers.Default) { withDevices { _, provider, owner ->
            val session = provider.bindToLifecycle(owner, Lifecycle(LifecycleState.Resumed),
                CaptureConfiguration(setOf(CaptureUseCase.Preview, CaptureUseCase.VideoCapture)))
            val before = session.frames.first { it != null }!!
            val files = FileSystem.applicationData(app)
            val fixture = denyMicrophone()
            try {
                val error = assertFailsWith<CaptureException> { session.startRecording(CaptureOutput(files, "denied.webm"), CaptureKind.VIDEO) }
                assertEquals(CaptureErrorCode.PermissionDenied, error.code)
                assertEquals(CapturePhase.Ready, session.state.value.phase)
                session.frames.first { it != null && it.serial > before.serial }
                assertNull(files.info("denied.webm"))
            } finally { fixture.restore() }
        } }
    }
    @Test fun voiceStreamsToStoragePausesAndDecodesAfterFinalization() = runTest {
        withContext(Dispatchers.Default) { recordAndDecode(CaptureKind.VOICE) }
    }
    @Test fun videoStreamsToStoragePausesAndDecodesAfterFinalization() = runTest {
        withContext(Dispatchers.Default) { recordAndDecode(CaptureKind.VIDEO_NOTE) }
    }
    private suspend fun recordAndDecode(kind: CaptureKind) = withDevices { factory, provider, owner ->
        val video = kind != CaptureKind.VOICE
        assertTrue(if (video) factory.captureCapabilities.videoPause else factory.captureCapabilities.pause)
        val session = provider.bindToLifecycle(owner, Lifecycle(LifecycleState.Resumed),
            CaptureConfiguration(if (video) setOf(CaptureUseCase.Preview, CaptureUseCase.VideoCapture) else setOf(CaptureUseCase.AudioCapture)))
        session.state.first { it.phase == CapturePhase.Ready }
        val files = FileSystem.applicationData(app)
        val path = "recording-${kind.name}.${provider.recordingExtension(kind)}"
        files.delete(path)
        session.startRecording(CaptureOutput(files, path), kind)
        delay(700); session.pauseRecording(true)
        val paused = session.state.value.progress.durationMs
        delay(300)
        assertTrue(session.state.value.progress.durationMs - paused < 100)
        session.pauseRecording(false); delay(700)
        val clip = session.finishRecording()
        assertEquals(path, clip.path); assertTrue(clip.durationMs in 500..5000)
        assertTrue(checkNotNull(files.info(path)?.size) > 100)
        if (video) assertTrue(decodedVideoWidth(app, path).await().toDouble() > 0)
        else assertTrue(decodedAudioSeconds(app, path).await().toDouble() in 0.3..5.0)
        provider.unbindAll(); assertNotNull(files.info(path)); files.delete(path)
    }
    @Test fun oversizedEncoderOutputFailsWithoutLeavingAnUnfinishedFile() = runTest {
        withContext(Dispatchers.Default) { withDevices { _, provider, owner ->
            val files = FileSystem.applicationData(app); files.delete("overflow.webm")
            val fixture = oversizedEncoder()
            try {
                val session = provider.bindToLifecycle(owner, Lifecycle(LifecycleState.Resumed), CaptureConfiguration(setOf(CaptureUseCase.AudioCapture)))
                session.state.first { it.phase == CapturePhase.Ready }
                session.startRecording(CaptureOutput(files, "overflow.webm"), CaptureKind.VOICE)
                session.state.first { it.phase == CapturePhase.Failed }
                session.shutdown(); assertNull(files.info("overflow.webm"))
            } finally { fixture.restore() }
        } }
    }
    @Test fun backgroundingRemovesAnUnfinishedRecordingAndDoesNotRestartIt() = runTest {
        withContext(Dispatchers.Default) { withDevices { factory, provider, owner ->
            val files = FileSystem.applicationData(app); files.delete("interrupted.webm")
            val tracks = observeTracks()
            try {
            val lifecycle = Lifecycle(LifecycleState.Resumed)
            val session = provider.bindToLifecycle(owner, lifecycle, CaptureConfiguration(setOf(CaptureUseCase.AudioCapture)))
            session.state.first { it.phase == CapturePhase.Ready }
            session.startRecording(CaptureOutput(files, "interrupted.webm"), CaptureKind.VOICE)
            delay(400)
            assertTrue(tracks.live > 0)
            val requests = tracks.requests
            factory.setActive(false); lifecycle.moveTo(LifecycleState.Created)
            session.state.first { it.phase == CapturePhase.Suspended }
            assertNull(files.info("interrupted.webm"))
            assertEquals(0, tracks.live)
            factory.setActive(true); lifecycle.moveTo(LifecycleState.Resumed)
            session.state.first { it.phase == CapturePhase.Ready }
            delay(100)
            assertEquals(requests, tracks.requests); assertEquals(0, tracks.live)
            assertEquals(0L, session.state.value.progress.durationMs); assertNull(files.info("interrupted.webm"))
            } finally { tracks.restore() }
        } }
    }
}
