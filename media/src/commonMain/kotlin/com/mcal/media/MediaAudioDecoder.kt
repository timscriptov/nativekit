package com.mcal.media

import com.mcal.runtime.AsyncCloseable
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

public class MediaAudioDecoder internal constructor(
    private val runtime: MediaRuntime, private val driver: MediaDecoderDriver,
    private val source: MediaSourceOwner, private val lease: MediaLease,
) : AsyncCloseable {
    public val info: MediaAudioInfo = driver.info
    private val gate = Mutex()
    private val tasks = mutableListOf<Deferred<*>>()
    private var completion: CompletableDeferred<Unit>? = null
    private var failure: MediaException? = null
    private val mutableState = MutableStateFlow<MediaDecoderState>(MediaDecoderState.Ready)
    public val state: StateFlow<MediaDecoderState> = mutableState.asStateFlow()
    private fun alive() {
        failure?.let { throw it }
        if (completion != null || runtime.isClosing) throw mediaClosed()
    }
    /** Copies a packet prefix of normalized, interleaved Float32. Offset/count and result use
     * frames. Bytes and arrays are never retained after completion. A cancelled operation closes
     * this decoder because its consumed prefix may be unknown; reopen explicitly.
     */
    public suspend fun read(destination: FloatArray, offsetFrames: Int = 0, frames: Int = destination.size / info.format.channels - offsetFrames): MediaAudioRead {
        val channels = info.format.channels
        require(destination.size % channels == 0 && offsetFrames >= 0 && frames in 0..65536 && offsetFrames <= destination.size/channels && frames <= destination.size/channels-offsetFrames)
        return operation {
            driver.read(destination, offsetFrames, frames).also { read ->
                if (read.frames !in 0..frames || read.firstFrame < 0 || read.timestampNanos < 0 || (frames > 0 && read.frames == 0 && !read.end))
                    throw MediaException(MediaFailure.Internal, "Invalid media read result")
                synchronized(runtime.lock) { mutableState.value = if (read.end) MediaDecoderState.EndOfStream else MediaDecoderState.Ready }
            }
        }
    }
    /** Discards buffered PCM and codec state. Returns the first available timeline frame;
     * consult info.positionAccuracyFrames for container precision and possible timestamp gaps.
     */
    public suspend fun seek(frame: Long): Long {
        require(frame >= 0)
        return operation { driver.seek(frame).also { if (it < 0) throw MediaException(MediaFailure.Internal, "Invalid seek result"); synchronized(runtime.lock) { mutableState.value = MediaDecoderState.Ready } } }
    }
    private suspend fun <T> operation(block: suspend () -> T): T {
        rejectMediaReentry(runtime)
        val parent = currentCoroutineContext()[MediaCall]
        val task = synchronized(runtime.lock) {
            alive()
            if (tasks.size >= 16) throw MediaException(MediaFailure.Limit, "Too many queued media operations")
            runtime.scope.async(start = CoroutineStart.LAZY) { gate.withLock { synchronized(runtime.lock) { alive() }; mediaCall(runtime, parent) { block() } } }.also { tasks += it }
        }
        try { task.start(); return task.await() }
        catch (error: Throwable) {
            withContext(NonCancellable) {
                task.cancel(); task.join()
                if (error !is CancellationException && !(error is MediaException && error.kind == MediaFailure.Closed)) {
                    synchronized(runtime.lock) {
                        if (completion == null && !runtime.isClosing) {
                            val next = error as? MediaException ?: MediaException(MediaFailure.Internal, "Media operation failed", error)
                            failure = failure ?: next; mutableState.value = MediaDecoderState.Failed(checkNotNull(failure))
                        }
                    }
                }
                try { closeAndJoin() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
            }
            if (error is CancellationException) { currentCoroutineContext().ensureActive(); throw mediaClosed() }
            throw error
        } finally { synchronized(runtime.lock) { tasks.removeAll { it === task } } }
    }
    override suspend fun closeAndJoin() {
        rejectMediaReentry(runtime)
        withContext(NonCancellable) {
            var first = false
            val done = synchronized(runtime.lock) { completion ?: CompletableDeferred<Unit>().also { completion = it; first = true } }
            if (first) {
                var failure: Throwable? = null
                suspend fun dispose(block: suspend () -> Unit) { try { block() } catch (next: Throwable) { if (failure == null) failure = next else if (failure !== next) failure!!.addSuppressed(next) } }
                dispose { driver.stop() }
                val snapshot = synchronized(runtime.lock) { tasks.toList() }
                snapshot.forEach { it.cancel() }; snapshot.forEach { dispose { it.join() } }
                dispose { driver.closeAndJoin() }
                dispose { source.close() }
                synchronized(runtime.lock) {
                    tasks.clear(); runtime.retire(this@MediaAudioDecoder); lease.release()
                    if (this@MediaAudioDecoder.failure == null) mutableState.value = MediaDecoderState.Closed
                }
                failure?.let { done.completeExceptionally(it) } ?: done.complete(Unit)
            }
            done.await()
        }
    }
}
