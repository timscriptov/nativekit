package com.mcal.media

import com.mcal.audio.*
import com.mcal.runtime.AsyncCloseable
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow

/** SDK implementation seam, not an adapter required from application code. */
internal interface MediaPlayerAudio : AsyncCloseable {
    suspend fun open(format: PcmFormat, options: MediaAudioPlayerOptions): MediaPlayerOutput
    suspend fun activate(): Boolean
}
internal interface MediaPlayerOutput : AsyncCloseable {
    val state: StateFlow<AudioStreamState>
    suspend fun write(pcm: FloatArray, offset: Int, frames: Int): Int
    suspend fun finish()
    suspend fun drain()
    suspend fun playback(): AudioPlaybackPosition
    fun setPaused(value: Boolean)
}
internal suspend fun sdkPlayerAudio(supplied: AudioRuntime?, owner: AudioOwner?, options: AudioRuntimeOptions): MediaPlayerAudio {
    val runtime = supplied ?: AudioRuntime.open(options, owner)
    val owned = supplied == null
    return object : MediaPlayerAudio {
        private var raw: AudioRuntime? = runtime
        override suspend fun activate(): Boolean = (raw ?: throw mediaClosed()).activate()
        override suspend fun open(format: PcmFormat, options: MediaAudioPlayerOptions): MediaPlayerOutput {
            val mixer = (raw ?: throw mediaClosed()).openMixer(options.output)
            try {
                val source = mixer.openChannel(format, options.source.copy(paused = true))
                return object : MediaPlayerOutput {
                    override val state = mixer.state
                    override suspend fun write(pcm: FloatArray, offset: Int, frames: Int) = source.write(pcm, offset, frames)
                    override suspend fun finish() { source.finish(); mixer.finish() }
                    override suspend fun drain() { mixer.drain() }
                    override suspend fun playback() = source.playback()
                    override fun setPaused(value: Boolean) { source.setPaused(value) }
                    override suspend fun closeAndJoin() { mixer.closeAndJoin() }
                }
            } catch (error: Throwable) {
                withContext(NonCancellable) { try { mixer.closeAndJoin() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) } }
                throw error
            }
        }
        override suspend fun closeAndJoin() {
            val input = raw; raw = null
            if (input != null && owned) input.closeAndJoin()
        }
    }
}
