@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.capture.apple

import kotlinx.coroutines.suspendCancellableCoroutine
import platform.darwin.*
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class AppleCaptureQueue {
    // A null attribute creates a serial queue. The C macro imports as a pointer, while
    // Apple dispatch objects/attributes use their Objective-C representation in Kotlin.
    val native:dispatch_queue_t=checkNotNull(dispatch_queue_create("com.mcal.nativekit.capture",null))
    fun post(block:()->Unit) {dispatch_async(native,block)}
    suspend fun <T> call(block:()->T):T=suspendCancellableCoroutine { pending ->
        post {
            if(pending.isActive)try {
                val result=block()
                if(pending.isActive)pending.resume(result)
            }catch(error:Throwable){if(pending.isActive)pending.resumeWithException(error)}
        }
    }
}
