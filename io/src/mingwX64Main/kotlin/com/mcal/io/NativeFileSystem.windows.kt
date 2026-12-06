@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.io

import kotlinx.cinterop.*
import platform.windows.*

private fun windowsError(operation: String): IoException = IoException("$operation failed (${GetLastError()})")
private fun missing(code: UInt, path: String): Boolean {
    if (code == ERROR_FILE_NOT_FOUND.toUInt()) return true
    if (code != ERROR_PATH_NOT_FOUND.toUInt()) return false
    // Windows uses PATH_NOT_FOUND for both missing parents and a file used as a parent.
    var parent = path.substringBeforeLast('/', "")
    while (parent.isNotEmpty()) {
        val attributes = memScoped { GetFileAttributesW(parent.wcstr.ptr) }
        if (attributes != INVALID_FILE_ATTRIBUTES) {
            if (attributes and FILE_ATTRIBUTE_DIRECTORY.toUInt() == 0u)
                throw IoException("A parent path is not a directory: $parent")
            return true
        }
        val parentError = GetLastError()
        if (parentError != ERROR_FILE_NOT_FOUND.toUInt() && parentError != ERROR_PATH_NOT_FOUND.toUInt())
            throw windowsError("Stat parent directory")
        parent = parent.substringBeforeLast('/', "")
    }
    return true
}
private fun windowsKind(attributes: UInt): FileKind = when {
    attributes and FILE_ATTRIBUTE_REPARSE_POINT.toUInt() != 0u -> FileKind.SymbolicLink
    attributes and FILE_ATTRIBUTE_DIRECTORY.toUInt() != 0u -> FileKind.Directory
    else -> FileKind.File
}
internal actual fun applicationDataRoot(): String = memScoped {
    val length = GetEnvironmentVariableW("LOCALAPPDATA".wcstr.ptr, null, 0u)
    if (length == 0u) throw StorageUnavailableException("LOCALAPPDATA is unavailable")
    val buffer = allocArray<UShortVar>(length.toInt())
    val count = GetEnvironmentVariableW("LOCALAPPDATA".wcstr.ptr, buffer, length)
    if (count == 0u || count >= length) throw StorageUnavailableException("Cannot read LOCALAPPDATA")
    val path = buffer.toKStringFromUtf16().replace('\\', '/')
    if (!(path.length >= 3 && path[1] == ':' && path[2] == '/') && !path.startsWith("//"))
        throw StorageUnavailableException("LOCALAPPDATA must be absolute")
    path
}
internal actual fun nativePathInfo(path: String): FileInfo? = memScoped {
    val value = alloc<WIN32_FILE_ATTRIBUTE_DATA>()
    if (GetFileAttributesExW(path.wcstr.ptr, GET_FILEEX_INFO_LEVELS.GetFileExInfoStandard, value.ptr) == 0) {
        val code = GetLastError()
        if (missing(code, path)) return@memScoped null
        throw windowsError("Stat path")
    }
    val kind = windowsKind(value.dwFileAttributes)
    val size = (value.nFileSizeHigh.toULong() shl 32) or value.nFileSizeLow.toULong()
    if (kind == FileKind.File && size > Long.MAX_VALUE.toULong()) throw IoLimitException("File size exceeds signed 64-bit offsets")
    FileInfo(kind, if (kind == FileKind.File) size.toLong() else null)
}
internal actual fun nativeCreateDirectory(path: String): Unit = memScoped {
    if (CreateDirectoryW(path.wcstr.ptr, null) != 0) return@memScoped
    if (GetLastError() == ERROR_ALREADY_EXISTS.toUInt()) {
        val attributes = GetFileAttributesW(path.wcstr.ptr)
        if (attributes != INVALID_FILE_ATTRIBUTES && attributes and FILE_ATTRIBUTE_DIRECTORY.toUInt() != 0u) return@memScoped
    }
    throw windowsError("Create directory")
}
internal actual fun nativeDeletePath(path: String): Boolean = memScoped {
    val attributes = GetFileAttributesW(path.wcstr.ptr)
    if (attributes == INVALID_FILE_ATTRIBUTES) {
        if (missing(GetLastError(), path)) return@memScoped false
        throw windowsError("Stat deleted path")
    }
    val removed = if (attributes and FILE_ATTRIBUTE_DIRECTORY.toUInt() != 0u) RemoveDirectoryW(path.wcstr.ptr)
        else DeleteFileW(path.wcstr.ptr)
    if (removed != 0) return@memScoped true
    if (missing(GetLastError(), path)) return@memScoped false
    throw windowsError("Delete path")
}
internal actual fun nativeDirectory(path: String): NativeDirectoryCursor {
    val attributes = memScoped { GetFileAttributesW(path.wcstr.ptr) }
    if (attributes == INVALID_FILE_ATTRIBUTES || attributes and FILE_ATTRIBUTE_DIRECTORY.toUInt() == 0u)
        throw IoException("Cannot open directory: $path")
    val data = nativeHeap.alloc<WIN32_FIND_DATAW>()
    val handle = memScoped { FindFirstFileW("$path/*".wcstr.ptr, data.ptr) }
    val empty = handle == INVALID_HANDLE_VALUE && GetLastError() == ERROR_FILE_NOT_FOUND.toUInt()
    if (handle == INVALID_HANDLE_VALUE && !empty) {
        val failure = windowsError("Open directory")
        nativeHeap.free(data); throw failure
    }
    return object : NativeDirectoryCursor {
        var first = true
        var ended = empty
        override fun next(): DirectoryEntry? {
            while (!ended) {
                if (!first && FindNextFileW(handle, data.ptr) == 0) {
                    if (GetLastError() != ERROR_NO_MORE_FILES.toUInt()) throw windowsError("Read directory")
                    ended = true; break
                }
                first = false
                val name = data.cFileName.toKStringFromUtf16()
                if (name == "." || name == "..") continue
                return DirectoryEntry(name, windowsKind(data.dwFileAttributes))
            }
            return null
        }
        override fun close() {
            try { if (!empty && FindClose(handle) == 0) throw windowsError("Close directory") }
            finally { nativeHeap.free(data) }
        }
    }
}
