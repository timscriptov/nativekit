package com.mcal.io

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

public class IoReentryException(message: String) : IoException(message)
private class LeaseContext : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<LeaseContext>
}
/** Acquires, scopes and joins one namespace lease. Cross-namespace/nested acquisition within
 * this context (including child coroutines) fails before waiting, avoiding lock-order deadlocks.
 * Do not launch detached work or acquire raw leases from inside the block.
 */
public suspend fun <T> FileSystem.withExclusiveLease(path: String, block: suspend () -> T): T {
    checkNoExclusiveLease()
    return exclusiveLease(path).use { withContext(LeaseContext()) { block() } }
}

/** Fails before acquiring another service mutex when already inside a scoped namespace lease. */
public suspend fun checkNoExclusiveLease() {
    if (currentCoroutineContext()[LeaseContext] != null) throw IoReentryException("Nested storage lease acquisition is forbidden")
}
