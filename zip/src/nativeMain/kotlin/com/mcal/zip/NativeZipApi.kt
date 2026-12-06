@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.zip

import com.mcal.io.RandomAccessSource
import com.mcal.io.Sink
import kotlin.coroutines.CoroutineContext
import kotlinx.cinterop.*
import kotlinx.coroutines.runBlocking
import platform.posix.memcpy

internal class ZipSourceBridge(val source: RandomAccessSource, var context: CoroutineContext) {
    val buffer = ByteArray(65536)
    var failure: Throwable? = null
}
internal class ZipSinkBridge(val sink: Sink, var context: CoroutineContext) {
    val buffer = ByteArray(65536)
    var failure: Throwable? = null
}
internal fun zipReadAt(context: COpaquePointer?, position: ULong, destination: CPointer<ByteVar>?, length: ULong): Long {
    val bridge = checkNotNull(context).asStableRef<ZipSourceBridge>().get()
    return try {
        require(position <= Long.MAX_VALUE.toULong() && length in 1uL..65536uL)
        val count = runBlocking(bridge.context) { bridge.source.readAt(position.toLong(), bridge.buffer, 0, length.toInt()) }
        check(count == -1 || count in 1..length.toInt()) { "Invalid ZIP source read count" }
        if (count < 0) 0L else {
            bridge.buffer.usePinned { memcpy(destination, it.addressOf(0), count.convert()) }
            count.toLong()
        }
    } catch (error: Throwable) { bridge.failure = error; -1L }
}
internal fun zipWrite(context: COpaquePointer?, source: CPointer<ByteVar>?, length: ULong): Long {
    val bridge = checkNotNull(context).asStableRef<ZipSinkBridge>().get()
    return try {
        require(length <= 65536uL)
        if (length != 0uL) bridge.buffer.usePinned { memcpy(it.addressOf(0), source, length.convert()) }
        runBlocking(bridge.context) { bridge.sink.write(bridge.buffer, 0, length.toInt()) }
        length.toLong()
    } catch (error: Throwable) { bridge.failure = error; -1L }
}
internal fun zipFlush(context: COpaquePointer?): Int {
    val bridge = checkNotNull(context).asStableRef<ZipSinkBridge>().get()
    return try { runBlocking(bridge.context) { bridge.sink.flush() }; 0 }
    catch (error: Throwable) { bridge.failure = error; -1 }
}

private typealias Open = CFunction<(COpaquePointer, COpaquePointer, CPointer<ULongVar>) -> Int>
private typealias Destroy = CFunction<(ULong) -> Int>
internal class ZipApi(val library: ZipLibrary) {
    val version = library.symbol("nk_zip_abi_version").reinterpret<CFunction<() -> UInt>>()
    private val lastError = library.symbol("nk_zip_last_error").reinterpret<CFunction<() -> CPointer<ByteVar>?>>()
    val openReader = library.symbol("nk_zip_reader_open").reinterpret<Open>()
    val closeReader = library.symbol("nk_zip_reader_destroy").reinterpret<Destroy>()
    val count = library.symbol("nk_zip_entry_count").reinterpret<CFunction<(ULong, CPointer<ULongVar>) -> Int>>()
    val info = library.symbol("nk_zip_entry_info_get").reinterpret<CFunction<(ULong, ULong, COpaquePointer) -> Int>>()
    val name = library.symbol("nk_zip_entry_name").reinterpret<CFunction<(ULong, ULong, UInt, CPointer<ByteVar>?, ULong) -> Int>>()
    val openEntry = library.symbol("nk_zip_entry_open").reinterpret<CFunction<(ULong, ULong, CPointer<ULongVar>) -> Int>>()
    val readEntry = library.symbol("nk_zip_stream_read").reinterpret<CFunction<(ULong, CPointer<ByteVar>, ULong, CPointer<UIntVar>, CPointer<UIntVar>) -> Int>>()
    val closeEntry = library.symbol("nk_zip_stream_destroy").reinterpret<Destroy>()
    val openWriter = library.symbol("nk_zip_writer_open").reinterpret<Open>()
    val start = library.symbol("nk_zip_writer_start").reinterpret<CFunction<(ULong, CPointer<ByteVar>?, ULong, UInt) -> Int>>()
    val write = library.symbol("nk_zip_writer_write").reinterpret<CFunction<(ULong, CPointer<ByteVar>?, ULong) -> Int>>()
    val finish = library.symbol("nk_zip_writer_finish").reinterpret<Destroy>()
    val closeWriter = library.symbol("nk_zip_writer_destroy").reinterpret<Destroy>()
    fun check(status: Int, failure: Throwable? = null) {
        if (status != 0) throw (failure ?: ZipException(status, lastError()?.toKString() ?: "ZIP operation failed ($status)"))
    }
}
internal fun MemScope.zipLimits(limits: ZipLimits): CPointer<ULongVar> = allocArray<ULongVar>(7).also {
    it[0] = limits.entries.toULong(); it[1] = limits.nameBytes.toULong(); it[2] = limits.retainedNameBytes.toULong()
    it[3] = limits.metadataReadBytes.toULong(); it[4] = limits.archiveBytes.toULong()
    it[5] = limits.entryBytes.toULong(); it[6] = limits.totalBytes.toULong()
}
