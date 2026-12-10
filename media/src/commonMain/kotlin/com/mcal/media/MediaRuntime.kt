package com.mcal.media

import com.mcal.io.RandomAccessSource
import com.mcal.audio.AudioRuntime
import com.mcal.audio.AudioOwner
import com.mcal.runtime.AsyncCloseable
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class MediaCall(val runtime: MediaRuntime, val parent: MediaCall?) : AbstractCoroutineContextElement(Key) {
    val active = atomic(true)
    companion object Key : CoroutineContext.Key<MediaCall>
}
internal suspend fun rejectMediaReentry(runtime: MediaRuntime) {
    runtime.owner?.checkReentry()
    var call = currentCoroutineContext()[MediaCall]
    while (call != null) {
        if (call.runtime === runtime && call.active.value) throw MediaException(MediaFailure.Busy, "Media source callbacks cannot re-enter their runtime")
        call = call.parent
    }
}
internal suspend fun <T> mediaCall(runtime: MediaRuntime, parent: MediaCall? = null, operation: suspend () -> T): T {
    val call = MediaCall(runtime, parent ?: currentCoroutineContext()[MediaCall])
    return withContext(call) { try { operation() } finally { call.active.value = false } }
}
internal class MediaLease(private val releaseBlock: () -> Unit) {
    private val released = atomic(false)
    fun release() { if (released.compareAndSet(false, true)) releaseBlock() }
}
internal class MediaSourceOwner(private val runtime: MediaRuntime, source: RandomAccessSource, private val owned: Boolean) {
    private var input: RandomAccessSource? = source
    private val gate = Mutex()
    private var failure: Throwable? = null
    suspend fun close() = withContext(NonCancellable) {
        gate.withLock {
            val source = input; input = null
            if (source != null && owned) {
                try { mediaCall(runtime) { source.closeAndJoin() } } catch (error: Throwable) { failure = error }
            }
            failure?.let { throw it }
        }
    }
}
internal class PendingMediaOpen<T : AsyncCloseable>(val task: Deferred<T>, val result: kotlinx.atomicfu.AtomicRef<T?>,
    private val source: MediaSourceOwner, private val lease: MediaLease) : AsyncCloseable {
    override suspend fun closeAndJoin() = withContext(NonCancellable) {
        var failure: Throwable? = null
        try { task.cancel(); task.join(); result.getAndSet(null)?.closeAndJoin() } catch (error: Throwable) { failure = error }
        try { source.close() } catch (error: Throwable) { if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error) }
        finally { lease.release() }
        failure?.let { throw it }; Unit
    }
}

/** Owns decoders, pending opens and their source leases. Close cancels operations and awaits
 * decoder/source disposal before releasing the driver. Source callbacks may suspend but cannot
 * call back into this same runtime. Applications supply bytes, not platform adapters.
 */
public class MediaRuntime internal constructor(internal val factory: MediaFactory, private val options: MediaRuntimeOptions,
    dispatcher: CoroutineDispatcher = Dispatchers.Default, parent: Job? = null, owner: MediaOwner? = null) : AsyncCloseable {
    internal val lock = SynchronizedObject()
    private val ownedBy = atomic(owner)
    internal val owner: MediaOwner? get() = ownedBy.value
    internal val scope = CoroutineScope(SupervisorJob(parent) + dispatcher)
    private val children = mutableListOf<AsyncCloseable>()
    private var completion: CompletableDeferred<Unit>? = null
    private var count = 0
    private var players = 0
    private var bytes = factory.bufferBytes
    public val decoderCount: Int get() = synchronized(lock) { count }
    public val playerCount: Int get() = synchronized(lock) { players }
    public val bufferBytesReserved: Int get() = synchronized(lock) { bytes }
    internal val isClosing: Boolean get() = synchronized(lock) { completion != null || !scope.isActive }
    internal fun alive() { if (isClosing) throw mediaClosed() }
    private fun reserve(request: MediaDecodeOptions): MediaLease = reserveBytes(request.reservedBytes.toLong())
    private fun reserveBytes(amount: Long): MediaLease = synchronized(lock) {
        alive()
        if (count >= options.maximumDecoders || amount > options.maximumBufferBytes - bytes)
            throw MediaException(MediaFailure.Limit, "Media decoders exceed their count or storage budget")
        val reserved = amount.toInt()
        count++; bytes += reserved
        MediaLease { synchronized(lock) { count--; bytes -= reserved } }
    }
    internal fun retire(resource: AsyncCloseable) { synchronized(lock) { children.removeAll { it === resource } } }
    internal fun <T : AsyncCloseable> createPlayer(amount: Int, countAsPlayer: Boolean = true, block: (MediaLease) -> T): T = synchronized(lock) {
        alive()
        if ((countAsPlayer && players >= options.maximumPlayers) || amount > options.maximumBufferBytes - bytes)
            throw MediaException(MediaFailure.Limit, "Media players exceed their count or storage budget")
        if (countAsPlayer) players++; bytes += amount
        val lease = MediaLease { synchronized(lock) { if (countAsPlayer) players--; bytes -= amount } }
        try { block(lease).also { children += it } } catch (error: Throwable) { lease.release(); throw error }
    }
    /** Owns the source, decoder, PCM queue and dedicated device output. A supplied AudioRuntime
     * is borrowed; otherwise the SDK creates one, inheriting the caller's window AudioOwner.
     */
    public suspend fun openAudioPlayer(source: RandomAccessSource, options: MediaAudioPlayerOptions = MediaAudioPlayerOptions(),
        decode: MediaDecodeOptions = MediaDecodeOptions(), audio: AudioRuntime? = null, closeSource: Boolean = true): MediaAudioPlayer {
        val owner = currentCoroutineContext()[AudioOwner] ?: this.owner?.inheritedAudio()
        return openMediaAudioPlayer(this, source, options, decode, closeSource) { sdkPlayerAudio(audio, owner, options.audioRuntime) }
    }
    /** Opens the SDK A/V player. The stable input is shared internally by both tracks.
     * Required audio failures are terminal; Disabled plays silent video with a monotonic clock.
     */
    public suspend fun openVideoPlayer(source: RandomAccessSource, options: MediaVideoPlayerOptions = MediaVideoPlayerOptions(),
        audio: AudioRuntime? = null, closeSource: Boolean = true): MediaVideoPlayer {
        val owner = currentCoroutineContext()[AudioOwner] ?: this.owner?.inheritedAudio()
        return openMediaVideoPlayer(this, source, options, closeSource) { sdkPlayerAudio(audio, owner, options.audio.audioRuntime) }
    }
    /** Transfers source ownership, including on failure/cancellation, unless closeSource=false.
     * The source's size and contents must remain stable until its decoder closes.
     */
    public suspend fun openAudio(source: RandomAccessSource, options: MediaDecodeOptions = MediaDecodeOptions(), closeSource: Boolean = true): MediaAudioDecoder {
        rejectMediaReentry(this)
        val input = MediaSourceOwner(this, source, closeSource)
        var lease: MediaLease? = null
        var pending: PendingMediaOpen<MediaAudioDecoder>? = null
        val result = atomic<MediaAudioDecoder?>(null)
        try {
            val parent = currentCoroutineContext()[MediaCall]
            val created = synchronized(lock) {
              val allocated = reserve(options); lease = allocated
              val task = scope.async(start = CoroutineStart.LAZY) {
                mediaCall(this@MediaRuntime, parent) {
                    var driver: MediaDecoderDriver? = null
                    try {
                        driver = factory.openAudio(source, options)
                        val decoder = MediaAudioDecoder(this@MediaRuntime, driver, input, allocated)
                        result.value = decoder; driver = null
                        synchronized(lock) { alive(); children += decoder }
                        decoder
                    } finally { if (driver != null) withContext(NonCancellable) { driver.closeAndJoin() } }
                }
              }
              PendingMediaOpen(task, result, input, allocated).also { pending = it; children += it }
            }
            created.task.start(); val decoder = created.task.await()
            currentCoroutineContext().ensureActive(); alive()
            result.value = null
            return decoder
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                try { pending?.closeAndJoin(); result.getAndSet(null)?.closeAndJoin() }
                catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
                try { input.close() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
                lease?.release()
            }
            if (error is CancellationException) { currentCoroutineContext().ensureActive(); if (isClosing) throw mediaClosed() }
            throw error
        } finally { pending?.let(::retire) }
    }
    /** Opens the SDK video decoder, taking the same source ownership and cancellation rules as openAudio. */
    public suspend fun openVideo(source: RandomAccessSource, options: MediaVideoDecodeOptions = MediaVideoDecodeOptions(), closeSource: Boolean = true): MediaVideoDecoder {
        rejectMediaReentry(this)
        val input = MediaSourceOwner(this, source, closeSource)
        var lease: MediaLease? = null
        var pending: PendingMediaOpen<MediaVideoDecoder>? = null
        val result = atomic<MediaVideoDecoder?>(null)
        try {
            val parent = currentCoroutineContext()[MediaCall]
            val created = synchronized(lock) {
              val allocated = reserveBytes(options.reservedBytes); lease = allocated
              val task = scope.async(start = CoroutineStart.LAZY) {
                mediaCall(this@MediaRuntime, parent) {
                    var driver: MediaVideoDecoderDriver? = null
                    try {
                        driver = factory.openVideo(source, options)
                        val decoder = MediaVideoDecoder(this@MediaRuntime, driver, input, allocated)
                        result.value = decoder; driver = null
                        synchronized(lock) { alive(); children += decoder }
                        decoder
                    } finally { if (driver != null) withContext(NonCancellable) { driver.closeAndJoin() } }
                }
              }
              PendingMediaOpen(task, result, input, allocated).also { pending = it; children += it }
            }
            created.task.start(); val decoder = created.task.await()
            currentCoroutineContext().ensureActive(); alive()
            result.value = null
            return decoder
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                try { pending?.closeAndJoin(); result.getAndSet(null)?.closeAndJoin() }
                catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
                try { input.close() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
                lease?.release()
            }
            if (error is CancellationException) { currentCoroutineContext().ensureActive(); if (isClosing) throw mediaClosed() }
            throw error
        } finally { pending?.let(::retire) }
    }
    override suspend fun closeAndJoin() {
        rejectMediaReentry(this)
        withContext(NonCancellable) {
            var first = false
            val done = synchronized(lock) { completion ?: CompletableDeferred<Unit>().also { completion = it; first = true } }
            if (first) {
                var failure: Throwable? = null
                suspend fun dispose(block: suspend () -> Unit) { try { block() } catch (next: Throwable) { if (failure == null) failure = next else if (failure !== next) failure!!.addSuppressed(next) } }
                scope.cancel()
                for (resource in synchronized(lock) { children.asReversed().toList() }) dispose { resource.closeAndJoin() }
                dispose { scope.coroutineContext[Job]?.join() }
                dispose { factory.closeAndJoin() }
                synchronized(lock) { children.clear(); bytes = 0 }
                dispose { ownedBy.getAndSet(null)?.retire(this@MediaRuntime) }
                failure?.let { done.completeExceptionally(it) } ?: done.complete(Unit)
            }
            done.await()
        }
    }
    public companion object {
        public suspend fun open(options: MediaRuntimeOptions = MediaRuntimeOptions(), owner: MediaOwner? = null): MediaRuntime = openMediaRuntime(options,owner)
    }
}
