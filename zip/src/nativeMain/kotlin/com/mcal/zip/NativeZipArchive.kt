@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.zip

import com.mcal.io.Source
import kotlinx.atomicfu.atomic
import kotlinx.cinterop.*
import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.ContinuationInterceptor

internal class NativeZipArchive(
    private val runtime: NativeZipRuntime,
    private var handle: ULong,
    private val reference: StableRef<ZipSourceBridge>,
    private val closeSource: Boolean,
    override val entries: List<ZipEntry>,
) : ZipArchive, NativeZipOwned {
    private val children = mutableListOf<NativeZipEntrySource>()
    private val bridge = reference.get()
    override suspend fun openEntry(index: Int): ZipEntrySource {
        var acquired: NativeZipEntrySource? = null
        try {
            return runtime.access(this) {
                require(index in entries.indices)
                memScoped {
                    val out = alloc<ULongVar>(); out.value = 0uL
                    runtime.api.check(runtime.api.openEntry(handle, index.toULong(), out.ptr))
                    check(out.value != 0uL)
                    NativeZipEntrySource(this@NativeZipArchive, out.value, entries[index]).also { children += it; acquired = it }
                }
            }
        } catch (error: Throwable) {
            try { acquired?.close() } catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
            throw error
        }
    }
    suspend fun read(entry: NativeZipEntrySource, destination: ByteArray, offset: Int, length: Int): Int = runtime.access(this) {
        check(entry.handle != 0uL) { "ZIP entry is closed" }
        require(offset >= 0 && length >= 0 && offset <= destination.size && length <= destination.size - offset)
        if (length == 0) return@access 0
        bridge.context = currentCoroutineContext().minusKey(ContinuationInterceptor); bridge.failure = null
        memScoped {
            val read = alloc<UIntVar>(); val verified = alloc<UIntVar>()
            val count = minOf(length, 65536)
            destination.usePinned { runtime.api.check(runtime.api.readEntry(entry.handle, it.addressOf(offset), count.toULong(), read.ptr, verified.ptr), bridge.failure) }
            check(read.value <= count.toUInt() && verified.value <= 1u)
            entry.setVerified(verified.value == 1u)
            if (read.value == 0u) { check(entry.verified) { "ZIP reader returned unverified EOF" }; -1 }
            else read.value.toInt()
        }
    }
    suspend fun closeEntry(entry: NativeZipEntrySource) { runtime.releaseEntry(this, entry) }
    fun disposeEntry(entry: NativeZipEntrySource) {
        val id = entry.handle
        if (id == 0uL) return
        entry.handle = 0uL; children.remove(entry)
        runtime.api.check(runtime.api.closeEntry(id))
    }
    override suspend fun close() { runtime.release(this) }
    override suspend fun dispose() {
        val id = handle
        if (id == 0uL) return
        handle = 0uL
        var failure: Throwable? = null
        try { runtime.api.check(runtime.api.closeReader(id)) } catch (error: Throwable) { failure = error }
        children.forEach { it.handle = 0uL }; children.clear()
        reference.dispose()
        try { if (closeSource) bridge.source.close() } catch (error: Throwable) { failure = zipCleanupFailure(failure, error) }
        failure?.let { throw it }
    }
}
internal class NativeZipEntrySource(
    private val owner: NativeZipArchive,
    var handle: ULong,
    override val entry: ZipEntry,
) : ZipEntrySource {
    private val checked = atomic(false)
    override val verified: Boolean get() = checked.value
    fun setVerified(value: Boolean) { checked.value = value }
    override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int = owner.read(this, destination, offset, length)
    override suspend fun close() { owner.closeEntry(this) }
}
