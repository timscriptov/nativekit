package com.mcal.platform.browser

import com.mcal.ui.*
import com.mcal.ui.runtime.*
import com.mcal.ui.layout.Arrangement
import com.mcal.ui.unit.dp

import com.mcal.audio.*
import com.mcal.platform.*
import kotlinx.browser.document
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.TimeSource

/** Application code uses the inherited window scope and common audio API. */
private class AudioApplication : NativeKitApplication {
    override val identity=com.mcal.platform.ApplicationIdentity("com.nativekit.platform.test","fixtures")
    val ready = CompletableDeferred<AudioOutput>()
    var output: AudioOutput? = null
    var stopped = false
    var closed = false
    override fun create(window: ApplicationWindow) {
        window.setContent { Text("NativeKit audio") }
        window.scope.launch {
            try {
                val audio = AudioRuntime.open()
                val stream = audio.openOutput(AudioStreamOptions(sampleRate = 48000, channels = 2))
                output = stream
                assertTrue(audio.activate())
                ready.complete(stream)
                awaitCancellation()
            } catch (error: Throwable) {
                ready.completeExceptionally(error)
                throw error
            } finally { stopped = true }
        }
    }
    override fun closed() {
        assertTrue(stopped)
        output?.let { assertEquals(AudioStreamState.Closed, it.state.value) }
        closed = true
    }
}

class BrowserAudioWindowTest {
    @Test fun windowJoinsInheritedAudioBeforeApplicationClosed() = runTest {
        verifyBrowserHostSourceAssets()
        withContext(Dispatchers.Default) {
            val started = TimeSource.Monotonic.markNow()
            val mount = "nativekit-audio-window-test"
            document.createElement("div").also {
                it.id = mount
                it.setAttribute("style", "position:fixed;left:0;top:0;width:390px;height:640px")
                document.body!!.appendChild(it)
            }
            val app = AudioApplication()
            val errors = mutableListOf<Throwable>()
            var running: BrowserApplication? = null
            try {
                val host = NativeKitBrowser.open(app, BrowserWindowOptions(mount, onError = errors::add))
                running = host
                val output = withTimeout(15_000) { app.ready.await() }
                output.writeFully(FloatArray(512) { .1f })
                output.drain()
                host.close(); host.awaitClosed()
                assertTrue(app.closed)
                assertEquals(AudioStreamState.Closed, output.state.value)
                assertTrue(errors.isEmpty(), errors.joinToString { it.message.orEmpty() })
            } finally {
                withContext(NonCancellable) {
                    running?.close()
                    try { running?.awaitClosed() }
                    finally { document.getElementById(mount)?.let { it.parentNode?.removeChild(it) } }
                }
            }
            println("NativeKit AudioWindow completed: appClosed=${app.closed}, childStopped=${app.stopped}, output=${app.output?.state?.value}, elapsedMs=${started.elapsedNow().inWholeMilliseconds}")
        }
    }
}
