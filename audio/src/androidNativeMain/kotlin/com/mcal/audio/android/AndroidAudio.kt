@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, com.mcal.audio.AudioHostApi::class)
package com.mcal.audio.android

import com.mcal.audio.*
import kotlinx.cinterop.*
import platform.android.*

/** NativeKit's NativeActivity host installs one process ApplicationContext, never an Activity. */
@AudioHostApi
public object AndroidAudio {
    /** Installed by NativeKitAndroid; callbacks use its SDK UI dispatcher. Detach before
     * releasing the Activity JNI references, and abandon all Java requests on host disposal.
     */
    public fun installFocusBroker(request: suspend (Long, Boolean) -> Int, abandon: suspend (Long) -> Unit): AutoCloseable =
        AndroidAudioFocus.install(request, abandon)
    public fun onFocusChanged(token: Long, change: Int) { AndroidAudioFocus.changed(token, change) }

    // Access belongs to Android's process main looper. Pin code together with the JNI global
    // because CPAL/NDK retains the context for the process, including activity recreation.
    private class ProcessContext(val vm: COpaquePointer, val context: jobject, val abi: NativeAudioAbi)
    private var process: ProcessContext? = null
    private var looper: COpaquePointer? = null
    public fun initialize(activity: COpaquePointer) {
        val current = checkNotNull(ALooper_forThread()) { "Android audio initialization needs the host main looper" }
        check(looper == null || looper == current) { "Android audio host changed its main looper" }
        looper = current
        val native = activity.reinterpret<ANativeActivity>().pointed
        val vm = checkNotNull(native.vm)
        process?.let { check(it.vm == vm) { "Android audio cannot change Java VM" }; return }
        val env = checkNotNull(native.env)
        val api = checkNotNull(env.pointed.value).pointed
        fun checkException() {
            if (api.ExceptionCheck!!(env) != 0.toUByte()) {
                api.ExceptionClear!!(env)
                throw AudioException(AudioFailure.Internal, "Android ApplicationContext operation failed")
            }
        }
        val library = openAudioLibrary()
        var type: jclass? = null
        var local: jobject? = null
        var global: jobject? = null
        try {
            val abi = NativeAudioAbi(library)
            type = api.GetObjectClass!!(env, native.clazz); checkException(); checkNotNull(type)
            val method = memScoped { api.GetMethodID!!(env,type,"getApplicationContext".cstr.ptr,"()Landroid/content/Context;".cstr.ptr) }
            checkException(); checkNotNull(method)
            local = api.CallObjectMethodA!!(env,native.clazz,method,null); checkException(); checkNotNull(local)
            global = api.NewGlobalRef!!(env,local); checkException(); checkNotNull(global)
            abi.initializeAndroid(vm,checkNotNull(global))
            process = ProcessContext(vm,checkNotNull(global),abi)
        } catch (error: Throwable) {
            global?.let { api.DeleteGlobalRef!!(env,it) }
            library.close(); throw error
        } finally {
            local?.let { api.DeleteLocalRef!!(env,it) }; type?.let { api.DeleteLocalRef!!(env,it) }
        }
    }
}
