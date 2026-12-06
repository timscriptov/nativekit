@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
package com.mcal.platform.android

import com.mcal.platform.android.interop.nk_android_log
import kotlinx.cinterop.*
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import platform.android.*
import platform.posix.*
import kotlin.concurrent.atomics.AtomicReference
import kotlin.coroutines.CoroutineContext

/** Process-owned main-looper dispatcher. Activity cancellation can still finish after onDestroy. */
internal class AndroidUiDispatcher private constructor() : CoroutineDispatcher() {
    private val thread = pthread_self()
    private val queue = AtomicReference<List<Runnable>>(emptyList())
    private val reader: Int
    private val writer: Int
    init {
        val descriptors = memScoped {
            val out = allocArray<IntVar>(2)
            check(pipe(out) == 0) { "Cannot create Android UI wake pipe" }
            out[0] to out[1]
        }
        reader = descriptors.first; writer = descriptors.second
        try {
            for (fd in listOf(reader, writer)) {
                check(fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) or O_NONBLOCK) == 0)
                check(fcntl(fd, F_SETFD, FD_CLOEXEC) == 0)
            }
            val reference = StableRef.create(this)
            if (ALooper_addFd(ALooper_forThread(), reader, -2, 1, staticCFunction(::onUiWork), reference.asCPointer()) != 1) {
                reference.dispose()
                error("Cannot attach Android UI dispatcher")
            }
        } catch (error: Throwable) { close(reader); close(writer); throw error }
    }
    override fun isDispatchNeeded(context: CoroutineContext): Boolean = pthread_self() != thread
    override fun dispatch(context: CoroutineContext, block: Runnable) {
        while (true) {
            val old = queue.load()
            if (queue.compareAndSet(old, old + block)) break
        }
        memScoped {
            val signal = alloc<ByteVar>(); signal.value = 1
            while (write(writer, signal.ptr, 1u) < 0 && errno == EINTR) Unit
            // EAGAIN means the already readable pipe will drain the entire queue.
        }
    }
    fun drain() {
        memScoped {
            val buffer = allocArray<ByteVar>(256)
            while (true) {
                val count = read(reader, buffer, 256u)
                if (count > 0) continue
                if (count < 0 && errno == EINTR) continue
                break
            }
        }
        queue.exchange(emptyList()).forEach {
            try { it.run() } catch (error: Throwable) { nk_android_log(error.stackTraceToString()) }
        }
    }
    companion object {
        private var installed: AndroidUiDispatcher? = null
        fun main(): AndroidUiDispatcher = installed?.also { check(pthread_self() == it.thread) }
            ?: AndroidUiDispatcher().also { installed = it }
    }
}
private fun onUiWork(fd: Int, events: Int, value: COpaquePointer?): Int {
    value?.asStableRef<AndroidUiDispatcher>()?.get()?.drain()
    return 1
}
