@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.io

import kotlinx.cinterop.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import platform.posix.*

/** Platform file paths, with UTF-8 on POSIX and UTF-16 on Windows. This is not a sandbox. */
public object NativeFiles {
    public suspend fun openRead(path: String): RandomAccessSource = acquire(path, "rb", false).let(::NativeSource)
    public suspend fun openWrite(path: String, mode: FileWriteMode = FileWriteMode.CreateOrTruncate): RandomAccessSink =
        acquire(path, if (mode == FileWriteMode.OpenExisting) "r+b" else "w+b", true).let(::NativeSink)

    private suspend fun acquire(path: String, mode: String, writable: Boolean): NativeHandle {
        require(path.isNotEmpty() && '\u0000' !in path)
        path.encodeToByteArray(throwOnInvalidSequence = true)
        var acquired: NativeHandle? = null
        try {
            return withContext(Dispatchers.IO) {
                val file = nativeOpenFile(path, mode) ?: throw fileError("Open file")
                NativeHandle(file, writable).also { acquired = it }
            }
        } catch (error: Throwable) {
            // withContext has prompt cancellation: the OS may have returned a handle already.
            try { acquired?.close() } catch (closeError: Throwable) { error.addSuppressed(closeError) }
            throw error
        }
    }
}

private class NativeSource(private val handle: NativeHandle) : RandomAccessSource {
    override suspend fun size(): Long = handle.size()
    override suspend fun readAt(position: Long, destination: ByteArray, offset: Int, length: Int): Int =
        handle.access { file ->
            checkRange(destination.size, offset, length); checkPosition(position, length)
            if (length == 0) return@access 0
            nativeSeekFile(file, position)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = destination.usePinned { fread(it.addressOf(offset), 1.convert(), length.convert(), file).toInt() }
                if (count > 0) return@access count
                if (feof(file) != 0) return@access -1
                if (ferror(file) != 0 && errno == EINTR) { clearerr(file); continue }
                throw fileError("Read file")
            }
            @Suppress("UNREACHABLE_CODE") -1
        }
    override suspend fun close() { handle.close() }
}

private class NativeSink(private val handle: NativeHandle) : RandomAccessSink {
    override suspend fun size(): Long = handle.size()
    override suspend fun writeAt(position: Long, source: ByteArray, offset: Int, length: Int) {
        handle.access { file ->
            checkRange(source.size, offset, length); checkPosition(position, length)
            if (length == 0) return@access
            nativeSeekFile(file, position)
            var done = 0
            while (done < length) {
                currentCoroutineContext().ensureActive()
                val count = source.usePinned { fwrite(it.addressOf(offset + done), 1.convert(), minOf(length - done, 64 * 1024).convert(), file).toInt() }
                if (count > 0) { done += count; continue }
                if (ferror(file) != 0 && errno == EINTR) { clearerr(file); continue }
                throw fileError("Write file")
            }
        }
    }
    override suspend fun resize(size: Long) {
        require(size >= 0)
        handle.access { file ->
            if (fflush(file) != 0) throw fileError("Flush file")
            nativeResizeFile(file, size)
        }
    }
    override suspend fun flush() { handle.access { if (fflush(it) != 0) throw fileError("Flush file") } }
    override suspend fun close() { handle.close() }
}

private class NativeHandle(file: CPointer<FILE>, private val writable: Boolean) {
    private val lock = Mutex()
    private var pointer: CPointer<FILE>? = file
    suspend fun <T> access(block: suspend (CPointer<FILE>) -> T): T = withContext(Dispatchers.IO) {
        lock.withLock { block(checkNotNull(pointer) { "File is closed" }) }
    }
    suspend fun size(): Long = access { file ->
        if (writable && fflush(file) != 0) throw fileError("Flush file")
        nativeFileSize(file)
    }
    suspend fun close() {
        withContext(NonCancellable + Dispatchers.IO) {
            lock.withLock {
                val file = pointer ?: return@withLock
                pointer = null
                if (fclose(file) != 0) throw fileError("Close file")
            }
        }
    }
}

internal fun fileError(operation: String): IoException {
    val code = errno
    return IoException("$operation failed ($code): ${strerror(code)?.toKString().orEmpty()}")
}
internal expect fun nativeOpenFile(path: String, mode: String): CPointer<FILE>?
internal expect fun nativeSeekFile(file: CPointer<FILE>, position: Long)
internal expect fun nativeFileSize(file: CPointer<FILE>): Long
internal expect fun nativeResizeFile(file: CPointer<FILE>, size: Long)
