@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.android

import com.mcal.io.NativeFiles
import com.mcal.io.RandomAccessSource
import com.mcal.platform.*
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import platform.android.*
import platform.posix.remove
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** All JNI state is confined to the Activity's main looper. */
internal class AndroidDocumentPicker(activity: COpaquePointer, private val dispatcher: CoroutineDispatcher) {
    private val native = activity.reinterpret<ANativeActivity>()
    private val env = checkNotNull(native.pointed.env)
    private val api get() = checkNotNull(env.pointed.value).pointed
    private val looper = checkNotNull(ALooper_forThread())
    private var reference: jobject? = null
    private val methods = mutableMapOf<String, jmethodID>()
    private val id = PickerOwners.allocate()
    private var next = 0L
    private var closed = false
    private val finished = CompletableDeferred<Unit>()
    private data class Item(val path: String, val name: String, val mime: String?)
    private class Pending(val continuation: CancellableContinuation<Unit>) { val items = mutableListOf<Item>() }
    private val requests = mutableMapOf<Long, Pending>()
    private val drops = Channel<PickedFile>(32, onUndeliveredElement = { (it as AndroidDroppedFile).disposeUndelivered() })
    val droppedFiles = drops.receiveAsFlow()

    init {
        var type: jclass? = null
        var bound = false
        try {
            reference = api.NewGlobalRef!!(env, native.pointed.clazz); androidJniCheck(env); checkNotNull(reference)
            type = api.GetObjectClass!!(env, reference); androidJniCheck(env); checkNotNull(type)
            memScoped {
                for ((name, signature) in signatures) {
                    val method = api.GetMethodID!!(env, type, name.cstr.ptr, signature.cstr.ptr)
                    androidJniCheck(env); methods[name] = checkNotNull(method) { "Missing Android picker method: $name" }
                }
                val callbacks = allocArray<JNINativeMethod>(3)
                callbacks[0].name = "nativeKitPickerFile".cstr.ptr
                callbacks[0].signature = "(JJLjava/lang/String;Ljava/lang/String;Ljava/lang/String;)V".cstr.ptr
                callbacks[0].fnPtr = staticCFunction(::pickerFile).reinterpret()
                callbacks[1].name = "nativeKitPickerDone".cstr.ptr
                callbacks[1].signature = "(JJI)V".cstr.ptr
                callbacks[1].fnPtr = staticCFunction(::pickerDone).reinterpret()
                callbacks[2].name = "nativeKitPickerClosed".cstr.ptr
                callbacks[2].signature = "(J)V".cstr.ptr
                callbacks[2].fnPtr = staticCFunction(::pickerClosed).reinterpret()
                check(api.RegisterNatives!!(env, type, callbacks, 3) == 0); androidJniCheck(env)
                PickerOwners.values[id] = this@AndroidDocumentPicker
                val args = allocArray<jvalue>(1); args[0].j = id; call("nativeKitBindPicker", args); bound = true
            }
        } catch (error: Throwable) {
            PickerOwners.values.remove(id)
            if (bound) try { call("nativeKitDisposePicker", null) } catch (_: Throwable) { }
            reference?.let { api.DeleteGlobalRef!!(env, it) }; reference = null
            throw error
        } finally { type?.let { api.DeleteLocalRef!!(env, it) } }
    }
    private fun alive() { check(!closed && ALooper_forThread() == looper) { "Picker belongs to its active main looper" } }
    private fun call(name: String, args: CPointer<jvalue>?) {
        api.CallVoidMethodA!!(env, reference, methods.getValue(name), args); androidJniCheck(env)
    }
    private fun cancel(token: Long) = memScoped {
        val args = allocArray<jvalue>(1); args[0].j = token; call("nativeKitCancelPicker", args)
    }
    suspend fun pick(options: FilePickerOptions): List<PickedFile> {
        alive(); currentCoroutineContext().ensureActive()
        require(options.mediaTypes.all { it.isNotBlank() && ',' !in it && '\u0000' !in it })
        check(next < Long.MAX_VALUE); val token = ++next
        try {
            suspendCancellableCoroutine<Unit> { continuation ->
                requests[token] = Pending(continuation)
                continuation.invokeOnCancellation {
                    val work = Runnable {
                        requests.remove(token)?.let { pending ->
                            pending.items.forEach { remove(it.path) }
                            if (!closed) cancel(token)
                        }
                    }
                    if (dispatcher.isDispatchNeeded(EmptyCoroutineContext)) dispatcher.dispatch(EmptyCoroutineContext, work) else work.run()
                }
                if (!continuation.isActive) return@suspendCancellableCoroutine
                try {
                    val types = androidJniString(env, options.mediaTypes.joinToString(","))
                    try { memScoped {
                        val args = allocArray<jvalue>(3); args[0].j = token
                        args[1].z = if (options.multiple) 1u else 0u; args[2].l = types
                        call("nativeKitPickFiles", args)
                    } } finally { api.DeleteLocalRef!!(env, types) }
                } catch (error: Throwable) { requests.remove(token)?.continuation?.resumeWithException(error) }
            }
            val items = checkNotNull(requests.remove(token)).items
            val opened = mutableListOf<PickedFile>()
            try {
                for (item in items) opened.add(AndroidPickedFile(item.path, item.name, item.mime, NativeFiles.openRead(item.path)))
                currentCoroutineContext().ensureActive()
                return opened
            } catch (error: Throwable) {
                withContext(NonCancellable) { opened.forEach { try { it.closeAndJoin() } catch (_: Throwable) { } } }
                items.forEach { remove(it.path) }
                throw error
            }
        } finally {
            requests.remove(token)?.items?.forEach { remove(it.path) }
        }
    }
    fun file(token: Long, path: String, name: String, mime: String?) {
        if (token == 0L) {
            val dropped = AndroidDroppedFile(path, name, mime)
            if (closed || drops.trySend(dropped).isFailure) dropped.disposeUndelivered()
            return
        }
        val pending = requests[token]
        if (closed || pending == null || !pending.continuation.isActive) remove(path)
        else pending.items.add(Item(path, name, mime))
    }
    fun done(token: Long, result: Int) {
        val pending = requests[token] ?: return
        if (!pending.continuation.isActive) return
        if (result == 0) pending.continuation.resume(Unit)
        else pending.continuation.resumeWithException(IllegalStateException("Android could not copy the selected documents"))
    }
    fun close() {
        if (closed) return
        alive(); closed = true
        drops.cancel()
        try { call("nativeKitDisposePicker", null) }
        catch (error: Throwable) { finished(); throw error }
        finally {
            val pending = requests.values.toList(); requests.clear()
            pending.forEach { p -> p.items.forEach { remove(it.path) }; p.continuation.cancel(CancellationException("Window closed")) }
        }
    }
    fun finished() {
        PickerOwners.values.remove(id)
        reference?.let { api.DeleteGlobalRef!!(env, it) }; reference = null
        finished.complete(Unit)
    }
    suspend fun awaitClosed() { finished.await() }
    companion object {
        private val signatures = mapOf("nativeKitBindPicker" to "(J)V", "nativeKitPickFiles" to "(JZLjava/lang/String;)V",
            "nativeKitCancelPicker" to "(J)V", "nativeKitDisposePicker" to "()V")
    }
}

private class AndroidDroppedFile(private val path: String, override val name: String,
    override val mediaType: String?) : PickedFile {
    private val mutex = Mutex()
    private var source: RandomAccessSource? = null
    private var closed = false
    // Called only for a channel element that was never transferred to a consumer.
    fun disposeUndelivered() { closed = true; remove(path) }
    private suspend fun source(): RandomAccessSource {
        check(!closed) { "File is closed" }
        return source ?: NativeFiles.openRead(path).also { source = it }
    }
    override suspend fun size(): Long = mutex.withLock { source().size() }
    override suspend fun readAt(position: Long, destination: ByteArray, offset: Int, length: Int): Int =
        mutex.withLock { source().readAt(position, destination, offset, length) }
    override suspend fun close() = withContext(NonCancellable) {
        mutex.withLock {
            if (!closed) {
                closed = true
                try { source?.closeAndJoin() } finally { source = null; remove(path) }
            }
        }
    }
}

private class AndroidPickedFile(private val path: String, override val name: String, override val mediaType: String?,
    private val source: RandomAccessSource) : PickedFile, RandomAccessSource by source {
    override suspend fun close() { try { source.closeAndJoin() } finally { remove(path) } }
    override suspend fun closeAndJoin() { close() }
}
@kotlin.native.concurrent.ThreadLocal
private object PickerOwners {
    private var next = 0L
    val values = mutableMapOf<Long, AndroidDocumentPicker>()
    fun allocate(): Long { check(next < Long.MAX_VALUE); return ++next }
}
private fun pickerFile(env: CPointer<JNIEnvVar>?, type: jclass?, owner: Long, token: Long,
    path: jstring?, name: jstring?, mime: jstring?) {
    try {
        val jni = checkNotNull(env); val location = androidJniText(jni, checkNotNull(path))
        val picker = PickerOwners.values[owner]
        if (picker == null) remove(location)
        else picker.file(token, location, androidJniText(jni, checkNotNull(name)), mime?.let { androidJniText(jni, it) })
    } catch (error: Throwable) { androidLog(error.stackTraceToString()) }
}
private fun pickerDone(env: CPointer<JNIEnvVar>?, type: jclass?, owner: Long, token: Long, result: Int) {
    try { PickerOwners.values[owner]?.done(token, result) } catch (error: Throwable) { androidLog(error.stackTraceToString()) }
}
private fun pickerClosed(env: CPointer<JNIEnvVar>?, type: jclass?, owner: Long) {
    try { PickerOwners.values[owner]?.finished() } catch (error: Throwable) { androidLog(error.stackTraceToString()) }
}
