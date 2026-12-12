@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.platform.browser

import com.mcal.ui.*
import com.mcal.ui.runtime.*
import com.mcal.ui.layout.Arrangement
import com.mcal.ui.unit.dp

import com.mcal.capture.*
import com.mcal.io.FileSystem
import kotlin.js.*
import org.khronos.webgl.*
import com.mcal.media.openMediaRuntime
import com.mcal.platform.*
import kotlinx.browser.document
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

private external interface MediaGamepadFixture : JsAny { fun restore() }

private fun withoutMediaTestGamepads(): MediaGamepadFixture = js("""{
    const previous = Object.getOwnPropertyDescriptor(navigator, 'getGamepads');
    Object.defineProperty(navigator, 'getGamepads', {configurable: true, value: () => []});
    return {restore() {
        if (previous) Object.defineProperty(navigator, 'getGamepads', previous);
        else delete navigator.getGamepads;
    }};
}""")

/** Actual MediaRecorder -> OPFS -> common Media API. No application codec adapter. */
class BrowserCaptureMediaTest {
    @Test fun capturedVoiceAndVideoDecodeAndSeek()=runTest(timeout=60.seconds) { withContext(Dispatchers.Default) {
        val mount="nativekit-capture-media-test"
        document.createElement("div").also { it.id=mount; it.setAttribute("style","position:fixed;left:0;top:0;width:390px;height:640px");document.body!!.appendChild(it) }
        val windowReady=CompletableDeferred<ApplicationWindow>(); val errors=mutableListOf<Throwable>()
        println("MEDIA_CAPTURE_STAGE storage")
        val files=withTimeout(10000) { FileSystem.applicationData("com.mcal.capture.media.tests") }
        var running: BrowserApplication?=null
        val gamepads = withoutMediaTestGamepads()
        try {
            println("MEDIA_CAPTURE_STAGE host")
            val host=withTimeout(10000) { NativeKitBrowser.open(object:NativeKitApplication {
                override val identity=com.mcal.platform.ApplicationIdentity("com.nativekit.platform.test","fixtures")
                override fun create(window:ApplicationWindow) { window.setContent { Text("Capture and Media") };windowReady.complete(window) }
            }, BrowserWindowOptions(mount,onError=errors::add)) }; running=host
            val window=windowReady.await()
            withContext(window.scope.coroutineContext.minusKey(Job)) {
                println("MEDIA_CAPTURE_STAGE window")
                for(kind in listOf(CaptureKind.VOICE,CaptureKind.VIDEO_NOTE,CaptureKind.VIDEO)) {
                    val path="record-${kind.name.lowercase()}.${window.capture.recordingExtension(kind)}"
                    files.delete(path)
                    val cases=if(kind==CaptureKind.VOICE) setOf(CaptureUseCase.AudioCapture)
                        else setOf(CaptureUseCase.VideoCapture)
                    println("MEDIA_CAPTURE_STAGE bind $kind")
                    val session=withTimeout(10000) { window.capture.bindToLifecycle(window.scope,window.lifecycle,CaptureConfiguration(cases)) }
                    try {
                        withTimeout(15000) { session.state.first { it.phase==CapturePhase.Ready || it.phase==CapturePhase.Failed } }
                        assertEquals(CapturePhase.Ready,session.state.value.phase)
                        println("MEDIA_CAPTURE_STAGE record $kind")
                        withTimeout(10000) { session.startRecording(CaptureOutput(files,path),kind) }
                        delay(900)
                        println("MEDIA_CAPTURE_STAGE finish $kind")
                        val clip=withTimeout(10000) { session.finishRecording() }; assertTrue(clip.mime.contains("opus"),clip.mime)
                        val root=openMediaRuntime()
                        try {
                            val reference=run {
                                val source=files.openRead(path)
                                try {
                                    val size=source.size();assertTrue(size in 1..2_000_000)
                                    val bytes=ByteArray(size.toInt());var at=0
                                    while(at<bytes.size) { val n=source.readAt(at.toLong(),bytes,at,bytes.size-at);assertTrue(n>0);at+=n }
                                    println("MEDIA_CAPTURE_STAGE reference $kind")
                                    withTimeout(10000) { decodeCaptureReference(bytes.toInt8Array()).await() }
                                } finally { source.closeAndJoin() }
                            }
                            println("MEDIA_CAPTURE_STAGE decode $kind")
                            val decoder=withTimeout(10000) { root.openAudio(files.openRead(path)) }
                            println("MEDIA_CAPTURE_STAGE opened $kind ${decoder.info}")
                            if (kind != CaptureKind.VOICE) {
                                val video = withTimeout(10000) { root.openVideo(files.openRead(path)) }
                                try {
                                    val info = video.info
                                    assertTrue(info.width > 0 && info.height > 0)
                                    val pixels = ByteArray(info.frameBytes)
                                    val timestamps = mutableListOf<Long>()
                                    var firstPixels: ByteArray? = null
                                    var changed = false
                                    var ended = false
                                    while (!ended) {
                                        val frame = video.read(pixels)
                                        ended = frame.end
                                        if (frame.bytes == 0) {
                                            assertTrue(ended, "Empty video frame must be EOF")
                                            continue
                                        }
                                        assertTrue(timestamps.size < 60, "Unexpected video frame count")
                                        assertEquals(pixels.size, frame.bytes)
                                        assertTrue(timestamps.isEmpty() || frame.timestampNanos >= timestamps.last())
                                        timestamps += frame.timestampNanos
                                        if (firstPixels == null) firstPixels = pixels.copyOf()
                                        else changed = changed || !pixels.contentEquals(firstPixels)
                                    }
                                    assertTrue(timestamps.size >= 4, "Recording only produced ${timestamps.size} video frames")
                                    assertTrue(timestamps.last() > timestamps.first())
                                    assertTrue(changed, "Recorded video frames must change")
                                    val expected = checkNotNull(firstPixels)
                                    assertTrue(expected.indices.any { it % 4 != 3 && expected[it] != 0.toByte() })
                                    assertEquals(timestamps.first(), video.seek(timestamps.first()))
                                    val replay = video.read(pixels)
                                    assertEquals(pixels.size, replay.bytes)
                                    assertEquals(timestamps.first(), replay.timestampNanos)
                                    assertContentEquals(expected, pixels)
                                    println("MEDIA_CAPTURE_VIDEO_DONE kind=$kind size=${info.width}x${info.height} frames=${timestamps.size}")
                                } finally { video.closeAndJoin() }
                            }
                            assertEquals("opus",decoder.info.codec);assertEquals(48000,decoder.info.format.sampleRate)
                            val channels=decoder.info.format.channels
                            val firstFrame=decoder.info.firstFrame
                            val buffer = FloatArray(257 * channels)
                            assertEquals(48000, reference.rate)
                            assertEquals(channels, reference.channels)
                            var frames = 0L
                            var nextFrame = firstFrame
                            var audible = false
                            var maximumError = 0f
                            var firstGap: Pair<Long, Long>? = null
                            var seekSampleOffset = -1
                            val target = firstFrame + 17
                            var seekFrame = -1L
                            while (true) {
                                val read = decoder.read(buffer)
                                assertTrue(read.firstFrame >= nextFrame, "Audio timeline must not overlap")
                                if (read.frames > 0) {
                                    if (read.firstFrame > nextFrame && firstGap == null) firstGap = nextFrame to read.firstFrame
                                    if (seekSampleOffset < 0 && target < read.firstFrame + read.frames) {
                                        seekFrame = maxOf(target, read.firstFrame)
                                        seekSampleOffset = (frames + seekFrame - read.firstFrame).toInt() * channels
                                    }
                                }
                                for (i in 0 until read.frames * channels) {
                                    val x = buffer[i]
                                    assertTrue(x.isFinite())
                                    audible = audible || kotlin.math.abs(x) > .0001f
                                    val position = frames.toInt() * channels + i
                                    assertTrue(position < reference.pcm.length)
                                    val expected = reference.pcm[position]
                                    assertTrue(expected.isFinite())
                                    maximumError = maxOf(maximumError, kotlin.math.abs(x - expected.coerceIn(-1f, 1f)))
                                }
                                nextFrame = read.firstFrame + read.frames
                                frames += read.frames
                                if (read.end) break
                            }
                            assertEquals(reference.frames.toLong(), frames)
                            assertTrue(maximumError < .0001f, "reference PCM error $maximumError")
                            assertTrue(frames in 10000..150000, "$kind: $frames frames")
                            assertTrue(audible)
                            assertTrue(seekSampleOffset >= 0)
                            assertEquals(seekFrame, decoder.seek(target))
                            val replay = decoder.read(buffer)
                            assertEquals(seekFrame, replay.firstFrame)
                            assertTrue(replay.frames > 0)
                            for (i in 0 until replay.frames * channels) {
                                assertEquals(reference.pcm[seekSampleOffset + i].coerceIn(-1f, 1f), buffer[i], .0001f)
                            }
                            firstGap?.let { (start, end) ->
                                assertEquals(end, decoder.seek(start))
                                val afterGap = decoder.read(buffer)
                                assertEquals(end, afterGap.firstFrame)
                                assertTrue(afterGap.frames > 0)
                            }
                            println("MEDIA_CAPTURE_OPUS_DONE kind=$kind first=$firstFrame frames=$frames mime=${clip.mime} referenceError=$maximumError")
                        } finally { root.closeAndJoin() }
                    } finally { session.shutdown();files.delete(path) }
                }
            }
            assertTrue(errors.isEmpty(),errors.joinToString { it.toString() })
        } finally { withContext(NonCancellable) {
            running?.close(); try { running?.awaitClosed() }
            finally {
                gamepads.restore()
                document.getElementById(mount)?.let { it.parentNode?.removeChild(it) }
            }
        } }
    } }
}

private external interface CapturePcmReference: JsAny {
    val rate: Int
    val channels: Int
    val frames: Int
    val pcm: Float32Array
}
private fun decodeCaptureReference(bytes: Int8Array): Promise<CapturePcmReference> = js("""(async () => {
    const context=new AudioContext({sampleRate:48000});
    try {
        const buffer=await context.decodeAudioData(bytes.buffer.slice(bytes.byteOffset,bytes.byteOffset+bytes.byteLength));
        const pcm=new Float32Array(buffer.length*buffer.numberOfChannels);
        for(let channel=0;channel<buffer.numberOfChannels;channel++) {
            const plane=buffer.getChannelData(channel);
            for(let frame=0;frame<buffer.length;frame++) pcm[frame*buffer.numberOfChannels+channel]=plane[frame];
        }
        return {rate:buffer.sampleRate,channels:buffer.numberOfChannels,frames:buffer.length,pcm};
    } finally { await context.close(); }
})()""")
