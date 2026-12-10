@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.android

import com.mcal.platform.*
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import platform.android.*
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class AndroidNotifications(activity: COpaquePointer, private val dispatcher: CoroutineDispatcher) {
    private val env = checkNotNull(activity.reinterpret<ANativeActivity>().pointed.env)
    private val native = activity.reinterpret<ANativeActivity>()
    private val api get() = checkNotNull(env.pointed.value).pointed
    private val looper = checkNotNull(ALooper_forThread())
    private val id = NotificationOwners.allocate()
    private val methods = mutableMapOf<String, jmethodID>()
    private val requests = mutableMapOf<Long, CancellableContinuation<PermissionStatus>>()
    private var reference: jobject? = null
    private var closed = false
    private var next = 0L
    init {
        var type: jclass? = null
        var bound = false
        try {
            reference = api.NewGlobalRef!!(env, native.pointed.clazz); androidJniCheck(env); checkNotNull(reference)
            type = api.GetObjectClass!!(env, reference); androidJniCheck(env); checkNotNull(type)
            memScoped {
                for ((name, signature) in signatures) {
                    val method = api.GetMethodID!!(env, type, name.cstr.ptr, signature.cstr.ptr)
                    androidJniCheck(env); methods[name] = checkNotNull(method) { "Missing Android notification method: $name" }
                }
                val callback = alloc<JNINativeMethod>()
                callback.name = "nativeKitNotificationResult".cstr.ptr; callback.signature = "(JJII)V".cstr.ptr
                callback.fnPtr = staticCFunction(::notificationResult).reinterpret()
                check(api.RegisterNatives!!(env, type, callback.ptr, 1) == 0); androidJniCheck(env)
                NotificationOwners.values[id] = this@AndroidNotifications
                val args = allocArray<jvalue>(1); args[0].j = id; call("nativeKitBindNotifications", args); bound = true
            }
        } catch (error: Throwable) {
            NotificationOwners.values.remove(id)
            if (bound) try { call("nativeKitDisposeNotifications", null) } catch (_: Throwable) { }
            reference?.let { api.DeleteGlobalRef!!(env, it) }; reference = null; throw error
        } finally { type?.let { api.DeleteLocalRef!!(env, it) } }
    }
    private fun alive() { check(!closed && ALooper_forThread() == looper) { "Notifications belong to their active main looper" } }
    private fun call(name: String, args: CPointer<jvalue>?) {
        api.CallVoidMethodA!!(env, reference, methods.getValue(name), args); androidJniCheck(env)
    }
    private fun cancel(token: Long) = memScoped {
        val args = allocArray<jvalue>(1); args[0].j = token; call("nativeKitCancelNotifications", args)
    }
    suspend fun request(): PermissionStatus {
        alive(); currentCoroutineContext().ensureActive()
        check(next < (1L shl 62) - 1); val token = ++next
        return suspendCancellableCoroutine { continuation ->
            requests[token] = continuation
            continuation.invokeOnCancellation {
                val work = Runnable { if (requests.remove(token) != null && !closed) cancel(token) }
                if (dispatcher.isDispatchNeeded(EmptyCoroutineContext)) dispatcher.dispatch(EmptyCoroutineContext, work) else work.run()
            }
            if (!continuation.isActive) return@suspendCancellableCoroutine
            try { memScoped {
                val args = allocArray<jvalue>(1); args[0].j = token; call("nativeKitRequestNotifications", args)
            } } catch (error: Throwable) { requests.remove(token)?.resumeWithException(error) }
        }
    }
    fun result(token: Long, granted: Int, error: Int) {
        val pending = requests.remove(token) ?: return
        if (!pending.isActive) return
        when (error) {
            1 -> pending.cancel(CancellationException("Notification request was cancelled"))
            2 -> pending.resume(PermissionStatus.Unavailable)
            0 -> pending.resume(if (granted != 0) PermissionStatus.Granted else PermissionStatus.Denied)
            else -> pending.resumeWithException(IllegalStateException("Android could not request notification permission"))
        }
    }
    fun notify(value: SystemNotification) {
        alive(); val title = androidJniString(env, value.title)
        try {
            val body = androidJniString(env, value.body)
            try { memScoped {
                val args = allocArray<jvalue>(2); args[0].l = title; args[1].l = body
                call("nativeKitShowNotification", args)
            } } finally { api.DeleteLocalRef!!(env, body) }
        } finally { api.DeleteLocalRef!!(env, title) }
    }
    fun close() {
        if (closed) return
        alive(); closed = true; NotificationOwners.values.remove(id)
        val pending = requests.toMap(); requests.clear()
        try {
            pending.keys.forEach { cancel(it) }
            call("nativeKitDisposeNotifications", null)
        } finally {
            pending.values.forEach { it.cancel(CancellationException("Window closed")) }
            reference?.let { api.DeleteGlobalRef!!(env, it) }; reference = null
        }
    }
    companion object {
        private val signatures = mapOf("nativeKitBindNotifications" to "(J)V", "nativeKitRequestNotifications" to "(J)V",
            "nativeKitCancelNotifications" to "(J)V", "nativeKitDisposeNotifications" to "()V",
            "nativeKitShowNotification" to "(Ljava/lang/String;Ljava/lang/String;)V")
    }
}
@kotlin.native.concurrent.ThreadLocal
private object NotificationOwners {
    private var next = 0L
    val values = mutableMapOf<Long, AndroidNotifications>()
    fun allocate(): Long { check(next < Long.MAX_VALUE); return ++next }
}
private fun notificationResult(env: CPointer<JNIEnvVar>?, type: jclass?, owner: Long, token: Long, granted: Int, error: Int) {
    try { NotificationOwners.values[owner]?.result(token, granted, error) } catch (error: Throwable) { androidLog(error.stackTraceToString()) }
}
