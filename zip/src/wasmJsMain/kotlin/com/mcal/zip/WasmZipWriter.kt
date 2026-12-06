@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.zip

import com.mcal.io.*
import kotlinx.coroutines.*
import org.khronos.webgl.*

internal class WasmZipWriter(private val runtime: WasmZipRuntime, private var handle: Int,
    private val destination: Sink, private val closeSink: Boolean) : ZipArchiveWriter, WasmZipOwned {
    private var disposed = false
    private suspend fun drain(reply: ZipReply) {
        checkZip(reply); currentCoroutineContext().ensureActive()
        for (index in 0 until reply.chunks.length) {
            currentCoroutineContext().ensureActive()
            val bytes = checkNotNull(reply.chunks[index]).toByteArray()
            check(bytes.size <= 65536); destination.write(bytes)
        }
        if (reply.flush) destination.flush()
    }
    private suspend fun abort(calls: ZipBridge, error: Throwable) {
        val id = handle; handle = 0
        if (id > 0) {
            try { checkZip(zipReply(calls.closeOutput(id))) }
            catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
        }
    }
    override suspend fun addFile(name: String, source: Source, compression: ZipCompression) {
        runtime.access(this) { calls ->
            check(handle > 0) { "ZIP writer is terminal" }
            val started = zipReply(calls.start(handle, name, if (compression == ZipCompression.Stored) 0 else 1))
            checkZip(started)
            try {
                drain(started)
                val bytes = ByteArray(65536)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = source.read(bytes)
                    if (count == -1) break
                    check(count in 1..bytes.size) { "Invalid ZIP input read count" }
                    val input = (if (count == bytes.size) bytes else bytes.copyOf(count)).toInt8Array()
                    drain(zipReply(calls.write(handle, input)))
                }
            } catch (error: Throwable) { abort(calls, error); throw error }
        }
    }
    override suspend fun addDirectory(name: String) {
        runtime.access(this) { calls ->
            check(handle > 0) { "ZIP writer is terminal" }
            val started = zipReply(calls.start(handle, name, 2)); checkZip(started)
            try { drain(started) } catch (error: Throwable) { abort(calls, error); throw error }
        }
    }
    override suspend fun finish() {
        runtime.access(this) { calls ->
            check(handle > 0) { "ZIP writer is terminal" }
            val id = handle; handle = 0
            drain(zipReply(calls.finish(id)))
        }
    }
    override suspend fun close() { runtime.release(this) }
    override suspend fun dispose(calls: ZipBridge) {
        if (disposed) return
        disposed = true; val id = handle; handle = 0
        var failure: Throwable? = null
        try { if (id > 0) checkZip(zipReply(calls.closeOutput(id))) } catch (error: Throwable) { failure = error }
        try { if (closeSink) destination.close() } catch (error: Throwable) { failure = zipCleanupFailure(failure, error) }
        failure?.let { throw it }
    }
}
