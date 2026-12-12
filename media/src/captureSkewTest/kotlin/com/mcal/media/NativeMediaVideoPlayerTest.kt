@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.media

import com.mcal.io.NativeFiles
import kotlinx.cinterop.toKString
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import platform.posix.getenv
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class NativeMediaVideoPlayerTest {
    @Test fun fragmentedMp4KeepsItsLateAudioStart() = runTest(timeout = 30.seconds) {
        withContext(Dispatchers.Default) {
            val file = checkNotNull(getenv("NATIVEKIT_CAPTURE_SKEW_MP4")?.toKString())
            val runtime = openMediaRuntime()
            try {
                val audio = runtime.openAudio(NativeFiles.openRead(file))
                val audioStart = try {
                    assertEquals(48_000, audio.info.format.sampleRate)
                    assertTrue(audio.info.firstFrame in 8_640..10_560)
                    val gap = audio.info.firstFrame
                    assertEquals(gap, audio.seek(4_800))
                    assertEquals(gap, audio.read(FloatArray(256)).firstFrame)
                    assertEquals(14_400, audio.seek(14_400))
                    val end = assertNotNull(audio.info.totalFrames)
                    assertTrue(end > gap)
                    assertEquals(end, audio.seek(end + 48_000))
                    assertTrue(audio.read(FloatArray(256)).end)
                    mediaFrameNanos(gap, 48_000)
                } finally {
                    audio.closeAndJoin()
                }
                val player = runtime.openVideoPlayer(NativeFiles.openRead(file))
                try {
                    val preview = withTimeout(3_000) { player.frame.first { it != null }!! }
                    assertTrue(preview.timestampNanos < audioStart)
                    assertEquals(0L, player.positionNanos())
                    for (target in listOf(70_000_000L, 300_000_000L)) {
                        val generation = player.frame.value!!.generation
                        player.seek(target)
                        val frame = withTimeout(3_000) {
                            player.frame.first { it != null && it.generation > generation }!!
                        }
                        assertTrue(frame.timestampNanos in target..(target + 40_000_000L))
                        assertEquals(target, player.positionNanos())
                    }
                    val generation = player.frame.value!!.generation
                    player.seek(0)
                    withTimeout(3_000) { player.frame.first { it != null && it.generation > generation } }
                    player.play()
                    val end = withTimeout(8_000) {
                        player.state.first { it == MediaVideoPlayerState.Ended || it is MediaVideoPlayerState.Failed }
                    }
                    if (end is MediaVideoPlayerState.Failed) throw end.error
                    assertTrue(player.positionNanos() >= audioStart)
                } finally {
                    player.closeAndJoin()
                }
                assertEquals(0, runtime.decoderCount)
                assertEquals(0, runtime.playerCount)
                assertEquals(0, runtime.bufferBytesReserved)
            } finally {
                runtime.closeAndJoin()
            }
        }
    }
}
