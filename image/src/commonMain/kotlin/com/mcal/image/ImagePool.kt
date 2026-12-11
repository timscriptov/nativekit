package com.mcal.image

import com.mcal.assets.AssetBytes
import com.mcal.runtime.AsyncCloseable
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Owns a bounded set of image decodes. Reservations include each decode's full workspace budget
 * plus a second workspace budget for bridge/frame copies and two encoded snapshots; later
 * caller-owned frame copies and codec internals are outside this sum.
 * Attach its closeAndJoin to the window/application lifecycle before destroying the runtime.
 */
@OptIn(ExperimentalCoroutinesApi::class)
public class ImagePool(
    parent: CoroutineScope,
    private val maximumReservedBytes: Long,
    private val maximumSequences: Int = 8,
) : AsyncCloseable {
    init {
        require(parent.coroutineContext[Job] != null)
        require(maximumReservedBytes > 0 && maximumSequences in 1..128)
    }
    private val owner = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(parent.coroutineContext + owner)
    private val lock = Mutex()
    internal var opener: suspend (AssetBytes, ImageLimits) -> ImageSequence = { encoded, limits -> ImageSequence.open(encoded, limits) }
    private val live = mutableSetOf<Lease>()
    private var reserved = 0L
    private var count = 0
    private var closed = false
    private var cleanupFailure: Throwable? = null
    private var closing: CompletableDeferred<Unit>? = null

    /** A full pool rejects immediately; it never creates an unbounded queue of encoded snapshots. */
    public suspend fun open(encoded: AssetBytes, limits: ImageLimits = ImageLimits()): Lease {
        val amount = limits.maxDecodeBytes * 2 + encoded.size.toLong() * 2
        var created: Lease? = null
        val task = lock.withLock {
            check(!closed && owner.isActive) { "Image pool is closed" }
            check(cleanupFailure == null) { "Image pool cleanup failed" }
            require(encoded.size in 1..limits.maxEncodedBytes)
            check(count < maximumSequences && amount <= maximumReservedBytes - reserved) { "Image pool budget exhausted" }
            count++; reserved += amount
            scope.async(start = CoroutineStart.ATOMIC) {
                var sequence: ImageSequence? = null
                var handedOff = false
                try {
                    sequence = opener(encoded, limits)
                    val lease = Lease(sequence, amount)
                    lock.withLock {
                        check(!closed) { "Image pool is closed" }
                        live.add(lease); created = lease; handedOff = true
                    }
                    lease
                } finally {
                    if (!handedOff) withContext(NonCancellable) {
                        try {
                            sequence?.closeAndJoin()
                            lock.withLock { count--; reserved -= amount }
                        } catch (error: Throwable) {
                            lock.withLock { cleanupFailure = error }
                            throw error
                        }
                    }
                }
            }
        }
        var delivered = false
        try {
            val lease = task.await()
            currentCoroutineContext().ensureActive()
            delivered = true
            return lease
        } finally { if (!delivered) withContext(NonCancellable) {
            if (!task.isCompleted) task.cancelAndJoin()
            lock.withLock { created }?.closeAndJoin()
        } }
    }
    public inner class Lease internal constructor(private val sequence: ImageSequence, private val amount: Long) : AsyncCloseable {
        private var closing: CompletableDeferred<Unit>? = null
        public val info: ImageInfo get() = sequence.info
        public suspend fun nextFrame(): ImageFrame? = sequence.nextFrame()
        /** Retains this lease's existing RAM reservation; no second sequence is opened. */
        public suspend fun reset() { sequence.reset() }
        override suspend fun closeAndJoin() = withContext(NonCancellable) {
            val (done, start) = lock.withLock {
                closing?.let { return@withLock it to false }
                val completion = CompletableDeferred<Unit>(); closing = completion; completion to true
            }
            if (start) {
                try {
                    sequence.closeAndJoin()
                    lock.withLock { live.remove(this@Lease); count--; reserved -= amount }
                    done.complete(Unit)
                }
                catch (error: Throwable) { done.completeExceptionally(error) }
            }
            done.await()
        }
    }
    override suspend fun closeAndJoin() = withContext(NonCancellable) {
        val (done, start) = lock.withLock {
            closing?.let { return@withLock it to false }
            val result = CompletableDeferred<Unit>(); closing = result; closed = true; owner.cancel(); result to true
        }
        if (start) {
            try {
                owner.join()
                val remaining = lock.withLock { live.toList() }
                var failure: Throwable? = lock.withLock { cleanupFailure }
                for (lease in remaining) try { lease.closeAndJoin() } catch (e: Throwable) {
                    if (failure == null) failure = e else failure.addSuppressed(e)
                }
                if (failure == null) done.complete(Unit) else done.completeExceptionally(failure)
            } catch (e: Throwable) { done.completeExceptionally(e) }
        }
        done.await()
    }
}
