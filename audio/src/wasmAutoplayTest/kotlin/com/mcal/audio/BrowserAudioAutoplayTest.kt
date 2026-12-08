package com.mcal.audio

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

/** Run separately in a fresh browser requiring document activation; do not capture a microphone. */
class BrowserAudioAutoplayTest {
    @Test fun playbackQueriesStayAvailableWhileActivationBlocksWrites() = runTest(timeout = 30.seconds) {
        withContext(Dispatchers.Default) {
            val runtime = AudioRuntime.open()
            try {
                val mixer = runtime.openMixer(AudioMixerOptions(output = AudioStreamOptions(sampleRate = 48000, channels = 2, queueFrames = 128), blockFrames = 128))
                assertEquals(AudioStreamState.Suspended, mixer.state.value, "This test requires a fresh browser enforcing document activation")
                val source = mixer.openChannel(PcmFormat(48000, 1), AudioMixerChannelOptions(queueFrames = 256))
                coroutineScope {
                    val producer = async { runCatching { source.writeFully(FloatArray(32000) { .1f }); source.finish() } }
                    delay(100)
                    withTimeout(2000) {
                        val stats = mixer.stats()
                        val position = source.playback()
                        assertTrue(stats.submittedFrames > 0)
                        assertEquals(0, stats.processedFrames)
                        assertEquals(0, position.sourceFrames); assertFalse(position.complete)
                        assertFalse(producer.isCompleted)
                    }
                    mixer.closeAndJoin()
                    assertTrue(producer.await().isFailure)
                }
                assertEquals(AudioStreamState.Closed, mixer.state.value)
                println("NATIVEKIT_AUDIO_AUTOPLAY_CLOCK_DONE state=Suspended processed=0 queries=available producerStopped=true closed=true")
            } finally { runtime.closeAndJoin() }
        }
    }
}
