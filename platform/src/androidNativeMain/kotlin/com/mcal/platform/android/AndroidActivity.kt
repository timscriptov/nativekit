@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.android

import cnames.structs.AInputEvent
import cnames.structs.AInputQueue
import cnames.structs.ANativeWindow
import kotlinx.cinterop.*
import platform.android.*
import platform.posix.*

internal fun androidLog(message: String) { __android_log_write(ANDROID_LOG_ERROR.toInt(), "NativeKit", message) }

/** Uses the toolchain's built-in NDK bindings, so consumers need no separate cinterop artifact. */
internal class AndroidActivity(
    pointer: COpaquePointer,
    private val onEvent: (Int, COpaquePointer?, Int) -> Unit,
    private val onInput: (COpaquePointer) -> Int,
    private val onFrame: (Long) -> Unit,
) {
    private var activity: CPointer<ANativeActivity>? = pointer.reinterpret()
    private val reference = StableRef.create(this)
    private var released = false
    private var queue: CPointer<AInputQueue>? = null
    private var destroyed = false
    private var pendingFrame = false
    private var content = intArrayOf(0, 0, 0, 0)

    init {
        try {
            val native = checkNotNull(activity)
            check(native.pointed.sdkVersion >= 26 && native.pointed.instance == null && ALooper_forThread() != null) {
                "NativeKit requires Android API 26+ and an unused NativeActivity on the main looper"
            }
            AndroidFrames.initialize()
            val callbacks = checkNotNull(native.pointed.callbacks).pointed
            callbacks.onStart = staticCFunction(::androidStart)
            callbacks.onResume = staticCFunction(::androidResume)
            callbacks.onPause = staticCFunction(::androidPause)
            callbacks.onStop = staticCFunction(::androidStop)
            callbacks.onDestroy = staticCFunction(::androidDestroy)
            callbacks.onWindowFocusChanged = staticCFunction(::androidFocus)
            callbacks.onNativeWindowCreated = staticCFunction(::androidWindow)
            callbacks.onNativeWindowResized = staticCFunction(::androidResize)
            callbacks.onNativeWindowDestroyed = staticCFunction(::androidWindowGone)
            callbacks.onNativeWindowRedrawNeeded = staticCFunction(::androidRedraw)
            callbacks.onInputQueueCreated = staticCFunction(::androidQueue)
            callbacks.onInputQueueDestroyed = staticCFunction(::androidQueueGone)
            callbacks.onConfigurationChanged = staticCFunction(::androidConfiguration)
            callbacks.onContentRectChanged = staticCFunction(::androidContent)
            callbacks.onLowMemory = staticCFunction(::androidLowMemory)
            native.pointed.instance = reference.asCPointer()
        } catch (error: Throwable) { reference.dispose(); throw error }
    }
    fun event(kind: Int, value: COpaquePointer? = null, code: Int = 0) {
        if (destroyed) return
        try { onEvent(kind, value, code) }
        catch (error: Throwable) { androidLog(error.stackTraceToString()); finish() }
    }
    fun destroy() {
        if (destroyed) return
        destroyed = true
        queue?.let(::AInputQueue_detachLooper); queue = null
        try { onEvent(5, null, 0) } catch (error: Throwable) { androidLog(error.stackTraceToString()) }
        finally {
            activity?.pointed?.instance = null; activity = null
            if (!pendingFrame) release()
        }
    }
    private fun release() { if (!released) { released = true; reference.dispose() } }
    fun finish() { activity?.let(::ANativeActivity_finish) }
    fun schedule() {
        if (destroyed || pendingFrame) return
        pendingFrame = true
        try { AndroidFrames.post(reference.asCPointer()) }
        catch (error: Throwable) { pendingFrame = false; throw error }
    }
    fun frame(nanos: Long) {
        pendingFrame = false
        if (destroyed) { release(); return }
        try { onFrame(nanos) } catch (error: Throwable) { androidLog(error.stackTraceToString()); finish() }
    }
    fun queueCreated(value: CPointer<AInputQueue>) {
        if (destroyed) return
        queue = value
        AInputQueue_attachLooper(value, ALooper_forThread(), -2, staticCFunction(::androidInputReady), reference.asCPointer())
    }
    fun queueDestroyed(value: CPointer<AInputQueue>) {
        AInputQueue_detachLooper(value)
        if (queue == value) { queue = null; event(11) }
    }
    fun drainInput(): Int = try {
        memScoped {
            val value = alloc<CPointerVar<AInputEvent>>()
            while (true) {
                val current = queue ?: break
                if (AInputQueue_getEvent(current, value.ptr) < 0) break
                val input = value.value ?: break
                if (AInputQueue_preDispatchEvent(current, input) != 0) continue
                val handled = try { onInput(input) } catch (error: Throwable) { androidLog(error.stackTraceToString()); 0 }
                AInputQueue_finishEvent(current, input, if (handled != 0) 1 else 0)
            }
        }
        1
    } catch (error: Throwable) { androidLog(error.stackTraceToString()); 1 }
    fun contentRect(rect: CPointer<ARect>) {
        content = rect.pointed.let { intArrayOf(it.left, it.top, it.right, it.bottom) }
        event(10)
    }
    fun insets(width: Int, height: Int): IntArray = intArrayOf(content[0], content[1],
        if (content[2] > content[0]) width - content[2] else 0,
        if (content[3] > content[1]) height - content[3] else 0)
    fun density(): Float {
        val native = activity ?: return 1f
        val config = AConfiguration_new() ?: return 1f
        try {
            AConfiguration_fromAssetManager(config, native.pointed.assetManager)
            val density = AConfiguration_getDensity(config)
            return if (density in 1 until 0xfffe) density / 160f else 1f
        } finally { AConfiguration_delete(config) }
    }
    fun readAsset(path: String): ByteArray {
        val native = checkNotNull(activity) { "Activity is destroyed" }
        val asset = AAssetManager_open(native.pointed.assetManager, path, AASSET_MODE_BUFFER.toInt())
            ?: error("NativeKit asset is missing: $path")
        try {
            val length = AAsset_getLength(asset).toLong()
            check(length in 1..32L * 1024 * 1024) { "Invalid NativeKit asset size: $path" }
            return ByteArray(length.toInt()).also { bytes -> bytes.usePinned { pinned ->
                var offset = 0
                while (offset < bytes.size) {
                    val count = AAsset_read(asset, pinned.addressOf(offset), (bytes.size - offset).toULong())
                    check(count > 0) { "Cannot read NativeKit asset: $path" }
                    offset += count
                }
            } }
        } finally { AAsset_close(asset) }
    }
}

/** Keep callback code loaded even when NativeActivity destroys its loader owner. */
private object AndroidFrames {
    private val library = dlopen("libandroid.so", RTLD_NOW or RTLD_LOCAL) ?: error("Cannot open libandroid")
    private val get = checkNotNull(dlsym(library, "AChoreographer_getInstance"))
        .reinterpret<CFunction<() -> COpaquePointer?>>()
    private val post = checkNotNull(dlsym(library, "AChoreographer_postFrameCallback"))
        .reinterpret<CFunction<(COpaquePointer?, CPointer<CFunction<(Long, COpaquePointer?) -> Unit>>?, COpaquePointer?) -> Unit>>()
    private val codeOwner: COpaquePointer = memScoped {
        val info = alloc<Dl_info>()
        check(dladdr(staticCFunction(::androidFrame).reinterpret<ByteVar>(), info.ptr) != 0)
        val name = checkNotNull(info.dli_fname).toKString()
        dlopen(name, RTLD_NOW or RTLD_LOCAL) ?: error("Cannot retain the NativeKit application library")
    }
    fun initialize() { check(codeOwner.rawValue.toLong() != 0L) }
    fun post(owner: COpaquePointer) { post(checkNotNull(get()), staticCFunction(::androidFrame), owner) }
}

private fun owner(activity: CPointer<ANativeActivity>?): AndroidActivity? =
    activity?.pointed?.instance?.asStableRef<AndroidActivity>()?.get()
private fun androidStart(a: CPointer<ANativeActivity>?) { owner(a)?.event(1) }
private fun androidResume(a: CPointer<ANativeActivity>?) { owner(a)?.event(2) }
private fun androidPause(a: CPointer<ANativeActivity>?) { owner(a)?.event(3) }
private fun androidStop(a: CPointer<ANativeActivity>?) { owner(a)?.event(4) }
private fun androidDestroy(a: CPointer<ANativeActivity>?) { owner(a)?.destroy() }
private fun androidFocus(a: CPointer<ANativeActivity>?, value: Int) { owner(a)?.event(6, code = value) }
private fun androidWindow(a: CPointer<ANativeActivity>?, value: CPointer<ANativeWindow>?) { owner(a)?.event(7, value) }
private fun androidResize(a: CPointer<ANativeActivity>?, value: CPointer<ANativeWindow>?) { owner(a)?.event(8, value) }
private fun androidWindowGone(a: CPointer<ANativeActivity>?, value: CPointer<ANativeWindow>?) { owner(a)?.event(9, value) }
private fun androidRedraw(a: CPointer<ANativeActivity>?, value: CPointer<ANativeWindow>?) { owner(a)?.event(12, value) }
private fun androidConfiguration(a: CPointer<ANativeActivity>?) { owner(a)?.event(10) }
private fun androidLowMemory(a: CPointer<ANativeActivity>?) { owner(a)?.event(13) }
private fun androidContent(a: CPointer<ANativeActivity>?, rect: CPointer<ARect>?) { if (rect != null) owner(a)?.contentRect(rect) }
private fun androidQueue(a: CPointer<ANativeActivity>?, queue: CPointer<AInputQueue>?) { if (queue != null) owner(a)?.queueCreated(queue) }
private fun androidQueueGone(a: CPointer<ANativeActivity>?, queue: CPointer<AInputQueue>?) { if (queue != null) owner(a)?.queueDestroyed(queue) }
private fun androidInputReady(fd: Int, events: Int, value: COpaquePointer?): Int =
    value?.asStableRef<AndroidActivity>()?.get()?.drainInput() ?: 1
private fun androidFrame(nanos: Long, value: COpaquePointer?) { value?.asStableRef<AndroidActivity>()?.get()?.frame(nanos) }
