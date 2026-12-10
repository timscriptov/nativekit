@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.android

import com.mcal.ui.geometry.UiRect
import com.mcal.ui.input.*
import com.mcal.ui.text.TextRange
import kotlinx.cinterop.*
import platform.android.*

/** Only this SDK driver knows about JNI. Application fields use UiTextInput on every target. */
internal class AndroidTextInput(activity: COpaquePointer, private val changed: () -> Unit) : UiTextInput {
    private val native = activity.reinterpret<ANativeActivity>()
    private val env = checkNotNull(native.pointed.env)
    private val looper = checkNotNull(ALooper_forThread())
    private val api get() = checkNotNull(env.pointed.value).pointed
    private var reference: jobject? = null
    private val methods = mutableMapOf<String, jmethodID>()
    private val id = AndroidTextOwners.allocate()
    private var closed = false
    private var active = true
    private var key: String? = null
    private var epoch: Long? = null
    private var edit: ((UiTextEdit) -> Unit)? = null
    private var submit: (() -> Unit)? = null
    var scale: Float = 1f
        set(value) { require(value.isFinite() && value > 0f); field = value }
    val ownsEditing: Boolean get() = !closed && active && key != null

    init {
        var type: jclass? = null
        try {
            reference = api.NewGlobalRef!!(env, native.pointed.clazz)
            checkException(); checkNotNull(reference)
            type = api.GetObjectClass!!(env, reference)
            checkException(); checkNotNull(type)
            memScoped {
                for ((name, signature) in signatures) {
                    val method = api.GetMethodID!!(env, type, name.cstr.ptr, signature.cstr.ptr)
                    checkException(); methods[name] = checkNotNull(method) { "Missing NativeKit system text method: $name" }
                }
                val callbacks = allocArray<JNINativeMethod>(2)
                callbacks[0].name = "nativeEdited".cstr.ptr
                callbacks[0].signature = "(JJJLjava/lang/String;IIII)V".cstr.ptr
                callbacks[0].fnPtr = staticCFunction(::androidTextEdited).reinterpret()
                callbacks[1].name = "nativeSubmitted".cstr.ptr
                callbacks[1].signature = "(JJ)V".cstr.ptr
                callbacks[1].fnPtr = staticCFunction(::androidTextSubmitted).reinterpret()
                val registered = api.RegisterNatives!!(env, type, callbacks, 2)
                checkException()
                check(registered == 0) { "Cannot bind NativeKit text callbacks" }
                val version = api.CallIntMethodA!!(env, reference, methods.getValue("nativeKitTextAbi"), null)
                checkException(); check(version == 1) { "Incompatible NativeKit Android text ABI" }
                AndroidTextOwners.values[id] = this@AndroidTextInput
                val args = allocArray<jvalue>(1); args[0].j = id
                call("nativeKitBindText", args)
            }
        } catch (error: Throwable) {
            AndroidTextOwners.values.remove(id)
            reference?.let { api.DeleteGlobalRef!!(env, it) }; reference = null
            throw error
        } finally { type?.let { api.DeleteLocalRef!!(env, it) } }
    }

    private fun alive() { check(!closed && ALooper_forThread() == looper) { "Android text input belongs to its active main looper" } }
    private fun checkException() = androidJniCheck(env)
    private fun call(name: String, args: CPointer<jvalue>?) {
        api.CallVoidMethodA!!(env, reference, methods.getValue(name), args); checkException()
    }
    private fun boolean(name: String, args: CPointer<jvalue>? = null): Boolean {
        val result = api.CallBooleanMethodA!!(env, reference, methods.getValue(name), args)
        checkException(); return result != 0.toUByte()
    }
    override fun open(key: String, text: String, bounds: UiRect) = open(key, text, bounds, false, false, false)
    override fun open(key: String, text: String, bounds: UiRect, sensitive: Boolean) = open(key, text, bounds, sensitive, false, false)
    override fun open(key: String, text: String, bounds: UiRect, sensitive: Boolean, singleLine: Boolean) = open(key, text, bounds, sensitive, singleLine, false)
    override fun open(key: String, text: String, bounds: UiRect, sensitive: Boolean, singleLine: Boolean, readOnly: Boolean) {
        alive()
        if (this.key != key) { this.key = key; epoch = null; edit = null; submit = null }
        val field = androidJniString(env, key)
        try { memScoped {
            val args = allocArray<jvalue>(8)
            args[0].l = field
            args[1].i = (bounds.x * scale).toInt(); args[2].i = (bounds.y * scale).toInt()
            args[3].i = (bounds.width * scale).toInt(); args[4].i = (bounds.height * scale).toInt()
            args[5].z = if (sensitive) 1u else 0u; args[6].z = if (singleLine) 1u else 0u
            args[7].z = if (readOnly) 1u else 0u
            call("nativeKitOpenText", args)
        } } finally { api.DeleteLocalRef!!(env, field) }
    }
    override fun updateEditingState(key: String, state: UiTextEditingState, onSubmit: () -> Unit, onEdit: (UiTextEdit) -> Unit) {
        alive(); if (key != this.key) return
        epoch = state.epoch; edit = onEdit; submit = onSubmit
        val field = androidJniString(env, key)
        try {
            val text = androidJniString(env, state.text)
            try { memScoped {
                val args = allocArray<jvalue>(8)
                args[0].l = field; args[1].l = text
                args[2].i = state.selection.start; args[3].i = state.selection.end
                args[4].j = state.epoch; args[5].j = state.acknowledgedEdit
                args[6].i = state.composition?.min ?: -1; args[7].i = state.composition?.max ?: -1
                call("nativeKitUpdateText", args)
            } } finally { api.DeleteLocalRef!!(env, text) }
        } finally { api.DeleteLocalRef!!(env, field) }
    }
    override fun requestKeyboard() { alive(); call("nativeKitRequestKeyboard", null) }
    override fun supportsTouchSelection(): Boolean = true
    override fun canPaste(): Boolean { alive(); return boolean("nativeKitHasClipboard") }
    override fun clipboard(): String? {
        alive()
        val result = api.CallObjectMethodA!!(env, reference, methods.getValue("nativeKitReadClipboard"), null)
        checkException()
        return result?.let { try { androidJniText(env, it) } finally { api.DeleteLocalRef!!(env, it) } }
    }
    override fun setClipboard(text: String) {
        alive(); check(writeClipboard(text)) { "Android declined clipboard writing" }
    }
    private fun writeClipboard(text: String): Boolean {
        val value = androidJniString(env, text)
        try { return memScoped {
            val args = allocArray<jvalue>(1); args[0].l = value
            boolean("nativeKitWriteClipboard", args)
        } } finally { api.DeleteLocalRef!!(env, value) }
    }
    override fun copyText(text: String, onComplete: (Boolean) -> Unit) { alive(); onComplete(writeClipboard(text)) }
    override fun close() {
        if (closed) return
        alive(); key = null; epoch = null; edit = null; submit = null
        call("nativeKitCloseText", null)
    }
    fun setActive(value: Boolean) {
        if (closed || value == active) return
        alive()
        // Finish composition before disabling delivery; Java invalidates old connections afterwards.
        memScoped {
            val args = allocArray<jvalue>(1); args[0].z = if (value) 1u else 0u
            call("nativeKitTextActive", args)
        }
        active = value
    }
    fun key(event: CPointer<cnames.structs.AInputEvent>): Boolean {
        if (!ownsEditing || AInputEvent_getSource(event) and 0x101 != 0x101) return false
        alive()
        return memScoped {
            val args = allocArray<jvalue>(8)
            args[0].i = AKeyEvent_getAction(event); args[1].i = AKeyEvent_getKeyCode(event)
            args[2].i = AKeyEvent_getRepeatCount(event); args[3].i = AKeyEvent_getMetaState(event)
            args[4].i = AInputEvent_getDeviceId(event); args[5].i = AKeyEvent_getScanCode(event)
            args[6].i = AKeyEvent_getFlags(event); args[7].i = AInputEvent_getSource(event)
            boolean("nativeKitHandleKey", args)
        }
    }
    fun dispose() {
        if (closed) return
        alive(); AndroidTextOwners.values.remove(id)
        key = null; edit = null; submit = null; epoch = null
        try { call("nativeKitDisposeText", null) }
        finally { closed = true; reference?.let { api.DeleteGlobalRef!!(env, it) }; reference = null }
    }
    fun edited(value: UiTextEdit) {
        if (ownsEditing && epoch == value.epoch) { edit?.invoke(value); changed() }
    }
    fun submitted(value: Long) {
        if (ownsEditing && epoch == value) { submit?.invoke(); changed() }
    }
    companion object {
        private val signatures = mapOf(
            "nativeKitTextAbi" to "()I", "nativeKitBindText" to "(J)V",
            "nativeKitOpenText" to "(Ljava/lang/String;IIIIZZZ)V",
            "nativeKitUpdateText" to "(Ljava/lang/String;Ljava/lang/String;IIJJII)V",
            "nativeKitRequestKeyboard" to "()V", "nativeKitTextActive" to "(Z)V",
            "nativeKitCloseText" to "()V", "nativeKitDisposeText" to "()V",
            "nativeKitHandleKey" to "(IIIIIIII)Z", "nativeKitHasClipboard" to "()Z",
            "nativeKitReadClipboard" to "()Ljava/lang/String;", "nativeKitWriteClipboard" to "(Ljava/lang/String;)Z",
        )
    }
}

@kotlin.native.concurrent.ThreadLocal
private object AndroidTextOwners {
    var next = 0L
    val values = mutableMapOf<Long, AndroidTextInput>()
    fun allocate(): Long { check(next < Long.MAX_VALUE); return ++next }
}

internal fun androidJniCheck(env: CPointer<JNIEnvVar>) {
    val api = checkNotNull(env.pointed.value).pointed
    if (api.ExceptionCheck!!(env) != 0.toUByte()) {
        api.ExceptionClear!!(env)
        error("Android system text operation failed")
    }
}
internal fun androidJniString(env: CPointer<JNIEnvVar>, text: String): jstring = memScoped {
    val api = checkNotNull(env.pointed.value).pointed
    val chars = allocArray<UShortVar>(maxOf(1, text.length))
    text.forEachIndexed { index, c -> chars[index] = c.code.toUShort() }
    val result = api.NewString!!(env, chars, text.length)
    androidJniCheck(env); checkNotNull(result)
}
internal fun androidJniText(env: CPointer<JNIEnvVar>, text: jstring): String {
    val api = checkNotNull(env.pointed.value).pointed
    val length = api.GetStringLength!!(env, text); androidJniCheck(env)
    val chars = api.GetStringChars!!(env, text, null); androidJniCheck(env)
    checkNotNull(chars)
    try { return CharArray(length) { chars[it].toInt().toChar() }.concatToString() }
    finally { api.ReleaseStringChars!!(env, text, chars) }
}
private fun androidTextEdited(env: CPointer<JNIEnvVar>?, type: jclass?, owner: Long, epoch: Long,
    sequence: Long, text: jstring?, anchor: Int, caret: Int, from: Int, to: Int) {
    try {
        val target = AndroidTextOwners.values[owner] ?: return
        if (env == null || text == null) return
        target.edited(UiTextEdit(androidJniText(env, text), TextRange(anchor, caret), epoch, sequence,
            if (from >= 0 && to > from) TextRange(from, to) else null))
    } catch (error: Throwable) { androidLog(error.stackTraceToString()) }
}
private fun androidTextSubmitted(env: CPointer<JNIEnvVar>?, type: jclass?, owner: Long, epoch: Long) {
    try { AndroidTextOwners.values[owner]?.submitted(epoch) }
    catch (error: Throwable) { androidLog(error.stackTraceToString()) }
}
