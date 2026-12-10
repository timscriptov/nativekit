@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.capture.apple

import kotlinx.coroutines.suspendCancellableCoroutine
import platform.darwin.*
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class AppleCaptureQueue {
    val native=checkNotNull(dispatch_queue_create("com.mcal.nativekit.capture",DISPATCH_QUEUE_SERIAL))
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
