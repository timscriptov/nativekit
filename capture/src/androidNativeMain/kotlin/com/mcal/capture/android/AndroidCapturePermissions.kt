@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.capture.android

import com.mcal.capture.*
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import platform.android.*
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Activity-bound system dialogs. JNI and all pending-request mutation belong to the main looper. */
internal class AndroidCapturePermissions(activity: COpaquePointer, private val dispatcher: CoroutineDispatcher) {
    private val native = activity.reinterpret<ANativeActivity>()
    private val env = checkNotNull(native.pointed.env)
    private val looper = checkNotNull(ALooper_forThread())
    private val api get() = checkNotNull(env.pointed.value).pointed
    private val methods = mutableMapOf<String, jmethodID>()
    private var reference: jobject? = null
    private var closed = false
    private var active = false
    private var next = 0L
    private data class Pending(val mask: Int, val continuation: CancellableContinuation<Unit>)
    private val requests = mutableMapOf<Long, Pending>()
    private val id = CapturePermissionOwners.allocate()
    init {
        var type: jclass? = null
        var bound = false
        try {
            reference = api.NewGlobalRef!!(env, native.pointed.clazz); checkException(); checkNotNull(reference)
            type = api.GetObjectClass!!(env, reference); checkException(); checkNotNull(type)
            memScoped {
                for ((name, signature) in signatures) {
                    val method = api.GetMethodID!!(env, type, name.cstr.ptr, signature.cstr.ptr)
                    checkException(); methods[name] = checkNotNull(method) { "Missing NativeKit capture system method: $name" }
                }
                val callback = alloc<JNINativeMethod>()
                callback.name = "nativeCapturePermissionResult".cstr.ptr
                callback.signature = "(JJIII)V".cstr.ptr
                callback.fnPtr = staticCFunction(::capturePermissionResult).reinterpret()
                val registered = api.RegisterNatives!!(env, type, callback.ptr, 1); checkException(); check(registered == 0)
                check(integer("nativeKitCaptureAbi") == 1) { "Incompatible capture permission ABI" }
                CapturePermissionOwners.values[id] = this@AndroidCapturePermissions
                val args = allocArray<jvalue>(1); args[0].j = id; call("nativeKitBindCapture", args); bound = true
            }
        } catch (error: Throwable) {
            CapturePermissionOwners.values.remove(id)
            if (bound) try { call("nativeKitDisposeCapture", null) } catch (_: Throwable) {}
            reference?.let { api.DeleteGlobalRef!!(env, it) }; reference = null; throw error
        } finally { type?.let { api.DeleteLocalRef!!(env, it) } }
    }
    private fun checkException() {
        if (api.ExceptionCheck!!(env) != 0.toUByte()) {
            api.ExceptionClear!!(env); throw CaptureException(CaptureErrorCode.Configuration, "Android capture system operation failed")
        }
    }
    private fun alive() { check(!closed && ALooper_forThread() == looper) { "Capture permissions belong to their Android main looper" } }
    private fun call(name: String, args: CPointer<jvalue>?) { api.CallVoidMethodA!!(env, reference, methods.getValue(name), args); checkException() }
    private fun integer(name: String, args: CPointer<jvalue>? = null): Int {
        val result = api.CallIntMethodA!!(env, reference, methods.getValue(name), args); checkException(); return result
    }
    fun features(): Int { alive(); return integer("nativeKitCaptureFeatures") }
    fun rotation(): Int { alive(); return integer("nativeKitCaptureRotation") }
    private fun granted(mask: Int): Int = memScoped {
        val args = allocArray<jvalue>(1); args[0].i = mask; integer("nativeKitCaptureGranted", args)
    }
    suspend fun request(mask: Int) {
        alive(); currentCoroutineContext().ensureActive()
        if (!active) throw CaptureException(CaptureErrorCode.Inactive, "Capture owner is not visible")
        if (granted(mask) == mask) return
        suspendCancellableCoroutine<Unit> { continuation ->
            check(next < Long.MAX_VALUE); val token = ++next
            requests[token] = Pending(mask, continuation)
            continuation.invokeOnCancellation {
                val work = Runnable { if (!closed && requests.remove(token) != null) cancel(token) }
                if (dispatcher.isDispatchNeeded(EmptyCoroutineContext)) dispatcher.dispatch(EmptyCoroutineContext, work) else work.run()
            }
            if (!continuation.isActive) return@suspendCancellableCoroutine
            try { memScoped {
                val args = allocArray<jvalue>(2); args[0].j = token; args[1].i = mask
                call("nativeKitRequestCapture", args)
            } } catch (error: Throwable) { requests.remove(token)?.continuation?.resumeWithException(error) }
        }
        currentCoroutineContext().ensureActive()
    }
    private fun cancel(token: Long) = memScoped {
        val args = allocArray<jvalue>(1); args[0].j = token; call("nativeKitCancelCapture", args)
    }
    fun result(token: Long, granted: Int, blocked: Int, error: Int) {
        alive()
        val pending = requests.remove(token) ?: return
        val continuation = pending.continuation
        if (!continuation.isActive) return
        when {
            error == 1 -> continuation.cancel(CancellationException("Capture permission request was cancelled"))
            error == 2 -> continuation.resumeWithException(CaptureException(CaptureErrorCode.Configuration, "Capture access is not enabled for this application"))
            error != 0 -> continuation.resumeWithException(CaptureException(CaptureErrorCode.Device, "Android could not request capture access"))
            blocked != 0 -> continuation.resumeWithException(CaptureException(CaptureErrorCode.PermissionBlocked, "Capture access is blocked in system settings"))
            granted and pending.mask != pending.mask -> continuation.resumeWithException(CaptureException(CaptureErrorCode.PermissionDenied, "Capture access was declined"))
            else -> continuation.resume(Unit)
        }
    }
    fun active(value: Boolean) {
        alive(); active = value
        memScoped { val args = allocArray<jvalue>(1); args[0].z = if (value) 1u else 0u; call("nativeKitCaptureActive", args) }
    }
    fun dispose() {
        if (closed) return
        alive(); CapturePermissionOwners.values.remove(id)
        val pending = requests.values.map { it.continuation }; requests.clear()
        try { call("nativeKitDisposeCapture", null) }
        finally {
            closed = true; active = false
            reference?.let { api.DeleteGlobalRef!!(env, it) }; reference = null
            pending.forEach { it.cancel(CancellationException("Capture owner was destroyed")) }
        }
    }
    companion object {
        private val signatures = mapOf(
            "nativeKitCaptureAbi" to "()I", "nativeKitBindCapture" to "(J)V",
            "nativeKitCaptureFeatures" to "()I", "nativeKitCaptureGranted" to "(I)I", "nativeKitCaptureRotation" to "()I",
            "nativeKitRequestCapture" to "(JI)V", "nativeKitCancelCapture" to "(J)V",
            "nativeKitCaptureActive" to "(Z)V", "nativeKitDisposeCapture" to "()V",
        )
    }
}
@kotlin.native.concurrent.ThreadLocal
private object CapturePermissionOwners {
    private var next = 0L
    val values = mutableMapOf<Long, AndroidCapturePermissions>()
    fun allocate(): Long { check(next < Long.MAX_VALUE); return ++next }
}
private fun capturePermissionResult(env: CPointer<JNIEnvVar>?, type: jclass?, owner: Long, token: Long, granted: Int, blocked: Int, error: Int) {
    try { CapturePermissionOwners.values[owner]?.result(token, granted, blocked, error) }
    catch (failure: Throwable) { __android_log_write(ANDROID_LOG_ERROR.toInt(), "NativeKit", failure.stackTraceToString()) }
}
