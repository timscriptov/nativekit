package com.mcal.zip

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** A lexical operation lease, not permission to bypass the owner gate in child jobs. */
internal class ZipCallContext(val runtime: Any, val owner: Any, val parent: ZipCallContext?) : AbstractCoroutineContextElement(Key) {
    val active = atomic(true)
    var job: Job? = null
    companion object Key : CoroutineContext.Key<ZipCallContext>
}
internal suspend fun activeZipCall(runtime: Any): ZipCallContext? {
    val context = currentCoroutineContext()
    var call = context[ZipCallContext]
    while (call != null) {
        if (call.runtime === runtime && call.active.value) {
            check(call.job === context[Job]) { "ZIP callbacks and child jobs cannot re-enter an active runtime" }
            return call
        }
        call = call.parent
    }
    return null
}
internal suspend fun <T> withZipCall(runtime: Any, owner: Any, operation: suspend () -> T): T {
    activeZipCall(runtime)
    return withZipFrame(runtime, owner, currentCoroutineContext()[ZipCallContext], operation)
}
internal suspend fun <T> withZipCleanup(runtime: Any, owner: Any, parent: ZipCallContext?, operation: suspend () -> T): T =
    withZipFrame(runtime, owner, parent, operation)
private suspend fun <T> withZipFrame(runtime: Any, owner: Any, parent: ZipCallContext?, operation: suspend () -> T): T {
    var inherited = parent ?: currentCoroutineContext()[ZipCallContext]
    while (inherited != null && !inherited.active.value) inherited = inherited.parent
    var prior = inherited
    while (prior != null) {
        check(!prior.active.value || prior.owner !== owner) { "A ZIP operation cannot recursively enter its own resource" }
        prior = prior.parent
    }
    val call = ZipCallContext(runtime, owner, inherited)
    return withContext(call) {
        call.job = currentCoroutineContext()[Job]
        try { currentCoroutineContext().ensureActive(); operation() } finally { call.active.value = false }
    }
}
internal fun zipCleanupFailure(first: Throwable?, next: Throwable): Throwable = first?.also { if (it !== next) it.addSuppressed(next) } ?: next
