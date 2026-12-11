@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.io

import kotlinx.cinterop.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import platform.windows.*
import platform.posix.memset
import kotlin.random.Random

private fun transactionError(operation: String) = IoException("$operation failed (${GetLastError()})")
internal actual suspend fun nativeExclusiveLease(path: String): IoResource {
    var acquired: HANDLE? = null
    try {
        withContext(Dispatchers.IO) { memScoped {
            val handle = CreateFileW(path.wcstr.ptr, GENERIC_READ.toUInt() or GENERIC_WRITE.toUInt(),
                (FILE_SHARE_READ or FILE_SHARE_WRITE).toUInt(), null, OPEN_ALWAYS.toUInt(), FILE_ATTRIBUTE_NORMAL.toUInt(), null)
            if (handle == INVALID_HANDLE_VALUE) throw transactionError("Open namespace lock")
            acquired = handle
        } }
        while (true) {
            currentCoroutineContext().ensureActive()
            val locked = withContext(Dispatchers.IO) { memScoped {
                val overlap = alloc<OVERLAPPED>(); memset(overlap.ptr, 0, sizeOf<OVERLAPPED>().convert())
                if (LockFileEx(acquired, (LOCKFILE_EXCLUSIVE_LOCK or LOCKFILE_FAIL_IMMEDIATELY).toUInt(), 0u, 1u, 0u, overlap.ptr) != 0) true
                else if (GetLastError() == ERROR_LOCK_VIOLATION.toUInt()) false
                else throw transactionError("Lock namespace")
            } }
            if (locked) break
            delay(10)
        }
        val owned = acquired; acquired = null
        return object : IoResource {
            private val lock = Mutex(); private var handle = owned
            override suspend fun close() { withContext(NonCancellable + Dispatchers.IO) { lock.withLock {
                val value = handle; handle = null
                if (value != null && CloseHandle(value) == 0) throw transactionError("Close namespace lock")
            } } }
        }
    } catch (error: Throwable) {
        withContext(NonCancellable + Dispatchers.IO) { acquired?.let { CloseHandle(it) }; acquired = null }; throw error
    }
}
internal actual suspend fun nativeAtomicWrite(path: String, bytes: ByteArray) {
    var handle: HANDLE? = null; var temporary: String? = null; var identity: Pair<UInt,ULong>? = null
    fun identify(value: HANDLE?): Pair<UInt,ULong> = memScoped {
        val info = alloc<BY_HANDLE_FILE_INFORMATION>()
        if (GetFileInformationByHandle(value, info.ptr) == 0) throw transactionError("Identify atomic file")
        info.dwVolumeSerialNumber to ((info.nFileIndexHigh.toULong() shl 32) or info.nFileIndexLow.toULong())
    }
    try {
        withContext(Dispatchers.IO) { memScoped {
            repeat(32) {
                if (handle != null) return@repeat
                val candidate = "$path.nativekit-${Random.nextLong().toULong().toString(16).padStart(16,'0')}"
                val value = CreateFileW(candidate.wcstr.ptr, GENERIC_WRITE.toUInt() or GENERIC_READ.toUInt(), FILE_SHARE_READ.toUInt(), null, CREATE_NEW.toUInt(), FILE_ATTRIBUTE_NORMAL.toUInt(), null)
                if (value != INVALID_HANDLE_VALUE) { handle = value; temporary = candidate; identity = identify(value) }
                else if (GetLastError() != ERROR_FILE_EXISTS.toUInt() && GetLastError() != ERROR_ALREADY_EXISTS.toUInt()) throw transactionError("Create atomic file")
            }
            if (handle == null) throw IoException("Unable to reserve atomic temporary file")
            var done = 0; val count = alloc<DWORDVar>()
            while (done < bytes.size) {
                currentCoroutineContext().ensureActive()
                val requested = minOf(bytes.size-done, 64*1024)
                val ok = bytes.usePinned { WriteFile(handle, it.addressOf(done), requested.toUInt(), count.ptr, null) }
                if (ok == 0 || count.value == 0u) throw transactionError("Write atomic file")
                done += count.value.toInt()
            }
            if (FlushFileBuffers(handle) == 0) throw transactionError("Sync atomic file")
        } }
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable + Dispatchers.IO) { memScoped {
            val old = handle; handle = null; if (CloseHandle(old) == 0) throw transactionError("Close atomic file")
            val current = CreateFileW(checkNotNull(temporary).wcstr.ptr, GENERIC_READ.toUInt(),
                (FILE_SHARE_READ or FILE_SHARE_WRITE or FILE_SHARE_DELETE).toUInt(), null, OPEN_EXISTING.toUInt(), FILE_FLAG_OPEN_REPARSE_POINT.toUInt(), null)
            if (current == INVALID_HANDLE_VALUE) throw transactionError("Inspect atomic file")
            try { if (identify(current) != identity) throw IoException("Atomic temporary file was replaced") } finally { CloseHandle(current) }
            if (MoveFileExW(checkNotNull(temporary).wcstr.ptr, path.wcstr.ptr, (MOVEFILE_REPLACE_EXISTING or MOVEFILE_WRITE_THROUGH).toUInt()) == 0) throw transactionError("Publish atomic file")
            temporary = null
        } }
    } finally { withContext(NonCancellable + Dispatchers.IO) {
        handle?.let { CloseHandle(it) }
        temporary?.let { name -> memScoped {
            val current = CreateFileW(name.wcstr.ptr, GENERIC_READ.toUInt(),
                (FILE_SHARE_READ or FILE_SHARE_WRITE or FILE_SHARE_DELETE).toUInt(), null, OPEN_EXISTING.toUInt(), FILE_FLAG_OPEN_REPARSE_POINT.toUInt(), null)
            if (current != INVALID_HANDLE_VALUE) { val ours = try { identify(current) == identity } finally { CloseHandle(current) }; if (ours) DeleteFileW(name.wcstr.ptr) }
        } }
    } }
}
