package com.mcal.runtime

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Terminal, idempotent disposal. Returning means all owned operations/resources have stopped.
 * Resources that also need immediate synchronous detachment implement [kotlin.AutoCloseable]
 * alongside this interface; their [closeAndJoin] still performs complete disposal on its own.
 */
public interface AsyncCloseable { public suspend fun closeAndJoin() }

/** An explicit resource owner. Owned resources must form an acyclic graph. */
public class ResourceOwner : AsyncCloseable {
    private val lock = Mutex()
    private val resources = mutableListOf<AsyncCloseable>()
    private var completion: CompletableDeferred<Unit>? = null

    /** Transfers ownership, including when the caller is cancelled during registration. */
    public suspend fun <T : AsyncCloseable> own(resource: T): T = withContext(NonCancellable) {
        require(resource !== this@ResourceOwner) { "A resource owner cannot own itself" }
        val accepted = lock.withLock {
            if (completion != null) false
            else { if (resources.none { it === resource }) resources += resource; true }
        }
        if (!accepted) {
            val failure = IllegalStateException("Resource owner is closed")
            try { resource.closeAndJoin() } catch (error: Throwable) { failure.addSuppressed(error) }
            throw failure
        }
        resource
    }

    /** Concurrent callers await the same teardown and observe the same failure. */
    override suspend fun closeAndJoin() {
        withContext(NonCancellable) {
            var first = false
            val done = lock.withLock {
                completion ?: CompletableDeferred<Unit>().also { completion = it; first = true }
            }
            if (first) {
                val owned = lock.withLock { resources.asReversed().toList().also { resources.clear() } }
                var failure: Throwable? = null
                for (resource in owned) {
                    try { resource.closeAndJoin() } catch (error: Throwable) {
                        if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error)
                    }
                }
                val error = failure
                if (error == null) done.complete(Unit) else done.completeExceptionally(error)
            }
            done.await()
        }
    }
}
