@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.zip

import kotlinx.coroutines.*
import org.khronos.webgl.*

internal class WasmZipArchive(private val runtime: WasmZipRuntime, private var handle: Int,
    override val entries: List<ZipEntry>, private val input: WasmZipSourceBridge, private val closeSource: Boolean) : ZipArchive, WasmZipOwned {
    private val children = mutableListOf<WasmZipEntrySource>()
    override suspend fun openEntry(index: Int): ZipEntrySource = runtime.access(this) { calls ->
        require(index in entries.indices)
        val reply = zipReply(calls.openEntry(handle, index))
        try {
            checkZip(reply); check(reply.handle > 0); currentCoroutineContext().ensureActive()
            WasmZipEntrySource(this, reply.handle, entries[index]).also { children += it }
        } catch (error: Throwable) {
            if (reply.status == 0 && reply.handle > 0) {
                try { checkZip(zipReply(calls.closeEntry(reply.handle))) }
                catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
            }
            throw error
        }
    }
    suspend fun read(entry: WasmZipEntrySource, destination: ByteArray, offset: Int, length: Int): Int {
        try {
            return runtime.access(this) { calls ->
                check(entry.handle > 0) { "ZIP entry is closed" }
                require(offset >= 0 && length >= 0 && offset <= destination.size && length <= destination.size - offset)
                if (length == 0) return@access 0
                val count = minOf(length, 65536)
                input.context = currentCoroutineContext(); input.failure = null
                val reply = zipReply(calls.read(entry.handle, count))
                currentCoroutineContext().ensureActive(); checkZip(reply, input.failure)
                check(reply.bytes.length <= count && (reply.bytes.length > 0 || reply.verified))
                val bytes = reply.bytes.toByteArray(); bytes.copyInto(destination, offset)
                entry.checked = reply.verified
                if (bytes.isEmpty()) -1 else bytes.size
            }
        } catch (error: CancellationException) {
            try { entry.close() } catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
            throw error
        }
    }
    suspend fun closeEntry(entry: WasmZipEntrySource) { runtime.releaseEntry(this, entry) }
    suspend fun disposeEntry(entry: WasmZipEntrySource, calls: ZipBridge) {
        val id = entry.handle; entry.handle = 0; children.remove(entry)
        if (id > 0) checkZip(zipReply(calls.closeEntry(id)))
    }
    override suspend fun close() { runtime.release(this) }
    override suspend fun dispose(calls: ZipBridge) {
        val id = handle; handle = 0
        children.forEach { it.handle = 0 }; children.clear()
        var failure: Throwable? = null
        try { if (id > 0) checkZip(zipReply(calls.closeReader(id))) } catch (error: Throwable) { failure = error }
        try { if (closeSource) input.source.close() } catch (error: Throwable) { failure = zipCleanupFailure(failure, error) }
        failure?.let { throw it }
    }
}
internal class WasmZipEntrySource(private val owner: WasmZipArchive, var handle: Int, override val entry: ZipEntry) : ZipEntrySource {
    var checked = false
    override val verified: Boolean get() = checked
    override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int = owner.read(this, destination, offset, length)
    override suspend fun close() { owner.closeEntry(this) }
}
