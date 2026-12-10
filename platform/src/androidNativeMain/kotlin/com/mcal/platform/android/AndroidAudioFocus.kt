@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, com.mcal.audio.AudioHostApi::class)
package com.mcal.platform.android

import com.mcal.audio.android.AndroidAudio
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import platform.android.*

internal class AndroidAudioFocus(activity: COpaquePointer, private val dispatcher: CoroutineDispatcher) {
    private val native = activity.reinterpret<ANativeActivity>()
    private val env = checkNotNull(native.pointed.env)
    private val api get() = checkNotNull(env.pointed.value).pointed
    private val looper = checkNotNull(ALooper_forThread())
    private val id = FocusOwners.allocate()
    private val methods = mutableMapOf<String, jmethodID>()
    private var reference: jobject? = null
    private var broker: AutoCloseable? = null
    private var closed = false
    init {
        var type: jclass? = null
        var bound = false
        try {
            reference = api.NewGlobalRef!!(env, native.pointed.clazz); androidJniCheck(env); checkNotNull(reference)
            type = api.GetObjectClass!!(env, reference); androidJniCheck(env); checkNotNull(type)
            memScoped {
                for ((name, signature) in signatures) {
                    val method = api.GetMethodID!!(env, type, name.cstr.ptr, signature.cstr.ptr)
                    androidJniCheck(env); methods[name] = checkNotNull(method) { "Missing Android audio focus method: $name" }
                }
                val callback = alloc<JNINativeMethod>()
                callback.name = "nativeKitAudioFocusChanged".cstr.ptr; callback.signature = "(JJI)V".cstr.ptr
                callback.fnPtr = staticCFunction(::focusChanged).reinterpret()
                check(api.RegisterNatives!!(env, type, callback.ptr, 1) == 0); androidJniCheck(env)
                FocusOwners.values[id] = this@AndroidAudioFocus
                val args = allocArray<jvalue>(1); args[0].j = id; call("nativeKitBindAudioFocus", args); bound = true
            }
            broker = AndroidAudio.installFocusBroker(::request, ::abandon)
        } catch (error: Throwable) {
            FocusOwners.values.remove(id)
            if (bound) try { call("nativeKitDisposeAudioFocus", null) } catch (_: Throwable) { }
            reference?.let { api.DeleteGlobalRef!!(env, it) }; reference = null
            throw error
        } finally { type?.let { api.DeleteLocalRef!!(env, it) } }
    }
    private fun alive() { check(!closed && ALooper_forThread() == looper) { "Audio focus belongs to its active main looper" } }
    private fun call(name: String, args: CPointer<jvalue>?) {
        api.CallVoidMethodA!!(env, reference, methods.getValue(name), args); androidJniCheck(env)
    }
    private suspend fun request(token: Long, recording: Boolean): Int {
        var acquired = false
        try {
            return withContext(dispatcher) {
                alive(); memScoped {
                    val args = allocArray<jvalue>(2); args[0].j = token; args[1].z = if (recording) 1u else 0u
                    val result = api.CallIntMethodA!!(env, reference, methods.getValue("nativeKitRequestAudioFocus"), args)
                    androidJniCheck(env); acquired = result >= 0; result
                }
            }
        } catch (error: Throwable) {
            if (acquired) withContext(NonCancellable + dispatcher) { if (!closed) abandonNow(token) }
            throw error
        }
    }
    private fun abandonNow(token: Long) = memScoped {
        val args = allocArray<jvalue>(1); args[0].j = token; call("nativeKitAbandonAudioFocus", args)
    }
    private suspend fun abandon(token: Long) { withContext(dispatcher) { if (!closed) abandonNow(token) } }
    fun changed(token: Long, change: Int) { if (!closed) AndroidAudio.onFocusChanged(token, change) }
    fun close() {
        if (closed) return
        alive(); closed = true
        try { broker?.close() } finally {
            broker = null; FocusOwners.values.remove(id)
            try { call("nativeKitDisposeAudioFocus", null) }
            finally { reference?.let { api.DeleteGlobalRef!!(env, it) }; reference = null }
        }
    }
    companion object {
        private val signatures = mapOf("nativeKitBindAudioFocus" to "(J)V", "nativeKitRequestAudioFocus" to "(JZ)I",
            "nativeKitAbandonAudioFocus" to "(J)V", "nativeKitDisposeAudioFocus" to "()V")
    }
}
@kotlin.native.concurrent.ThreadLocal
private object FocusOwners {
    private var next = 0L
    val values = mutableMapOf<Long, AndroidAudioFocus>()
    fun allocate(): Long { check(next < Long.MAX_VALUE); return ++next }
}
private fun focusChanged(env: CPointer<JNIEnvVar>?, type: jclass?, owner: Long, token: Long, change: Int) {
    try { FocusOwners.values[owner]?.changed(token, change) } catch (error: Throwable) { androidLog(error.stackTraceToString()) }
}
