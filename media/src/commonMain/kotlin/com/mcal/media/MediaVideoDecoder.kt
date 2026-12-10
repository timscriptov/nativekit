package com.mcal.media

import com.mcal.runtime.AsyncCloseable
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

public class MediaVideoDecoder internal constructor(
    private val runtime: MediaRuntime, private val driver: MediaVideoDecoderDriver,
    private val source: MediaSourceOwner, private val lease: MediaLease,
) : AsyncCloseable {
    public val info: MediaVideoInfo = driver.info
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
    /** Copies one complete RGBA8 frame. Caller storage is never retained. Cancellation closes
     * the decoder after its active host operation and source callbacks have settled. */
    public suspend fun read(destination: ByteArray, offsetBytes: Int = 0): MediaVideoRead {
        require(offsetBytes >= 0 && offsetBytes <= destination.size && info.frameBytes <= destination.size - offsetBytes)
        return operation {
            driver.read(destination, offsetBytes).also { read ->
                if (read.bytes !in listOf(0, info.frameBytes) || read.durationNanos < 0 || (read.bytes == 0 && !read.end))
                    throw MediaException(MediaFailure.Internal, "Invalid video frame result")
                synchronized(runtime.lock) { mutableState.value = if (read.end) MediaDecoderState.EndOfStream else MediaDecoderState.Ready }
            }
        }
    }
    /** Decodes from a random-access frame and retains the first frame at/after the target,
     * within positionAccuracyNanos. With no remaining frame, returns the requested timestamp
     * and the next read reports EOF. */
    public suspend fun seek(timestampNanos: Long): Long {
        require(timestampNanos >= 0)
        return operation { driver.seek(timestampNanos).also {
            if (it < 0 || (it < timestampNanos && timestampNanos - it > info.positionAccuracyNanos)) throw MediaException(MediaFailure.Internal, "Invalid video seek result")
            synchronized(runtime.lock) { mutableState.value = MediaDecoderState.Ready }
        } }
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
                    tasks.clear(); runtime.retire(this@MediaVideoDecoder); lease.release()
                    if (this@MediaVideoDecoder.failure == null) mutableState.value = MediaDecoderState.Closed
                }
                failure?.let { done.completeExceptionally(it) } ?: done.complete(Unit)
            }
            done.await()
        }
    }
}
