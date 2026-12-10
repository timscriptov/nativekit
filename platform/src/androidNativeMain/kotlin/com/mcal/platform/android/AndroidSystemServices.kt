@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.android

import com.mcal.platform.*
import kotlinx.cinterop.*
import platform.android.*
import kotlinx.coroutines.CoroutineDispatcher

internal class AndroidSystemServices(activity: COpaquePointer, dispatcher: CoroutineDispatcher) : SystemServices by UnavailableSystemServices {
    private val native = activity.reinterpret<ANativeActivity>()
    private val env = checkNotNull(native.pointed.env)
    private val api get() = checkNotNull(env.pointed.value).pointed
    private val looper = checkNotNull(ALooper_forThread())
    private var reference: jobject? = null
    private var method: jmethodID? = null
    private val picker: AndroidDocumentPicker
    private val notifications: AndroidNotifications

    init {
        var type: jclass? = null
        var pickerForCleanup: AndroidDocumentPicker? = null
        try {
            reference = api.NewGlobalRef!!(env, native.pointed.clazz)
            androidJniCheck(env); checkNotNull(reference)
            type = api.GetObjectClass!!(env, reference)
            androidJniCheck(env); checkNotNull(type)
            method = memScoped { api.GetMethodID!!(env, type, "nativeKitOpenUrl".cstr.ptr, "(Ljava/lang/String;)Z".cstr.ptr) }
            androidJniCheck(env); checkNotNull(method) { "Missing NativeKit system URL method" }
            picker = AndroidDocumentPicker(activity, dispatcher); pickerForCleanup = picker
            notifications = AndroidNotifications(activity, dispatcher)
        } catch (error: Throwable) {
            try { pickerForCleanup?.close() } catch (_: Throwable) { }
            reference?.let { api.DeleteGlobalRef!!(env, it) }; reference = null
            throw error
        } finally { type?.let { api.DeleteLocalRef!!(env, it) } }
    }
    override suspend fun pickFiles(options: FilePickerOptions): List<PickedFile> = picker.pick(options)
    override val droppedFiles get() = picker.droppedFiles
    override suspend fun requestPermission(permission: SystemPermission): PermissionStatus = notifications.request()
    override suspend fun notify(notification: SystemNotification) { notifications.notify(notification) }
    override fun openUrl(url: String) {
        check(reference != null && ALooper_forThread() == looper) { "Window is closed or called from another looper" }
        require(url.isNotBlank() && '\u0000' !in url) { "Invalid URL" }
        val value = androidJniString(env, url)
        try { memScoped {
            val args = allocArray<jvalue>(1); args[0].l = value
            val opened = api.CallBooleanMethodA!!(env, reference, method, args)
            androidJniCheck(env); check(opened != 0.toUByte()) { "No application can open the URL" }
        } } finally { api.DeleteLocalRef!!(env, value) }
    }
    fun close() {
        check(ALooper_forThread() == looper) { "System services belong to their main looper" }
        try { notifications.close() } finally {
            try { picker.close() }
            finally { reference?.let { api.DeleteGlobalRef!!(env, it) }; reference = null; method = null }
        }
    }
    suspend fun awaitClosed() { picker.awaitClosed() }
}
