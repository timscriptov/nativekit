@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.android

import com.mcal.ui.runtime.UiScene
import com.mcal.ui.semantics.*
import com.mcal.ui.text.TextRange
import kotlinx.cinterop.*
import platform.android.*

internal class AndroidAccessibility(activity: COpaquePointer, private val scene: UiScene, private val changed: () -> Unit) {
    private val env = checkNotNull(activity.reinterpret<ANativeActivity>().pointed.env)
    private val native = activity.reinterpret<ANativeActivity>()
    private val api get() = checkNotNull(env.pointed.value).pointed
    private val looper = checkNotNull(ALooper_forThread())
    private val id = AccessibilityOwners.allocate()
    private val methods = mutableMapOf<String, jmethodID>()
    private var reference: jobject? = null
    private var closed = false
    private var snapshot: String? = null
    private var density = 0f
    init {
        var type: jclass? = null
        var bound = false
        try {
            reference = api.NewGlobalRef!!(env, native.pointed.clazz); androidJniCheck(env); checkNotNull(reference)
            type = api.GetObjectClass!!(env, reference); androidJniCheck(env); checkNotNull(type)
            memScoped {
                for ((name, signature) in signatures) {
                    val method = api.GetMethodID!!(env, type, name.cstr.ptr, signature.cstr.ptr)
                    androidJniCheck(env); methods[name] = checkNotNull(method) { "Missing Android accessibility method: $name" }
                }
                val callback = alloc<JNINativeMethod>()
                callback.name = "nativeKitAccessibilityAction".cstr.ptr
                callback.signature = "(JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;IIF)Z".cstr.ptr
                callback.fnPtr = staticCFunction(::accessibilityAction).reinterpret()
                check(api.RegisterNatives!!(env, type, callback.ptr, 1) == 0); androidJniCheck(env)
                AccessibilityOwners.values[id] = this@AndroidAccessibility
                val args = allocArray<jvalue>(1); args[0].j = id; call("nativeKitBindAccessibility", args); bound = true
            }
        } catch (error: Throwable) {
            AccessibilityOwners.values.remove(id)
            if (bound) try { call("nativeKitDisposeAccessibility", null) } catch (_: Throwable) { }
            reference?.let { api.DeleteGlobalRef!!(env, it) }; reference = null; throw error
        } finally { type?.let { api.DeleteLocalRef!!(env, it) } }
    }
    private fun alive() { check(!closed && ALooper_forThread() == looper) { "Accessibility belongs to its active main looper" } }
    private fun call(name: String, args: CPointer<jvalue>?) {
        api.CallVoidMethodA!!(env, reference, methods.getValue(name), args); androidJniCheck(env)
    }
    fun update(scale: Float) {
        alive(); val value = scene.semantics().encodeAccessibilitySnapshot()
        if (snapshot == value && density == scale) return
        val text = androidJniString(env, value)
        try { memScoped {
            val args = allocArray<jvalue>(2); args[0].l = text; args[1].f = scale
            call("nativeKitUpdateAccessibility", args)
        } } finally { api.DeleteLocalRef!!(env, text) }
        snapshot = value; density = scale
    }
    fun action(key: String, name: String, text: String?, anchor: Int, caret: Int, value: Float): Boolean {
        alive()
        val action = UiAccessibilityAction.entries.firstOrNull { it.name == name } ?: return false
        val selection = if (anchor >= 0 && caret >= 0) TextRange(anchor, caret) else null
        val request = UiAccessibilityRequest(key, action, text, selection, value.takeIf { it.isFinite() })
        return scene.performAccessibilityAction(request).also { if (it) changed() }
    }
    fun close() {
        if (closed) return
        alive(); closed = true; AccessibilityOwners.values.remove(id)
        try { call("nativeKitDisposeAccessibility", null) }
        finally { reference?.let { api.DeleteGlobalRef!!(env, it) }; reference = null }
    }
    companion object {
        private val signatures = mapOf("nativeKitBindAccessibility" to "(J)V", "nativeKitUpdateAccessibility" to "(Ljava/lang/String;F)V",
            "nativeKitDisposeAccessibility" to "()V")
    }
}
@kotlin.native.concurrent.ThreadLocal
private object AccessibilityOwners {
    private var next = 0L
    val values = mutableMapOf<Long, AndroidAccessibility>()
    fun allocate(): Long { check(next < Long.MAX_VALUE); return ++next }
}
private fun accessibilityAction(env: CPointer<JNIEnvVar>?, type: jclass?, owner: Long, key: jstring?, action: jstring?,
    text: jstring?, anchor: Int, caret: Int, value: Float): UByte {
    return try {
        val target = AccessibilityOwners.values[owner] ?: return 0u
        val jni = checkNotNull(env)
        if (target.action(androidJniText(jni, checkNotNull(key)), androidJniText(jni, checkNotNull(action)),
                text?.let { androidJniText(jni, it) }, anchor, caret, value)) 1u else 0u
    } catch (error: Throwable) { androidLog(error.stackTraceToString()); 0u }
}
