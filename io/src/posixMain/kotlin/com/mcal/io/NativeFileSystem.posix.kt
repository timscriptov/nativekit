@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.io

import kotlinx.cinterop.*
import platform.posix.*

internal actual fun nativePathInfo(path: String): FileInfo? = posixPathInfo(path, followLinks = false)
private fun posixPathInfo(path: String, followLinks: Boolean): FileInfo? = memScoped {
    val value = alloc<stat>()
    if ((if (followLinks) stat(path, value.ptr) else lstat(path, value.ptr)) != 0) {
        if (errno == ENOENT) return@memScoped null
        throw fileError("Stat path")
    }
    val kind = when (value.st_mode.toInt() and S_IFMT.toInt()) {
        S_IFREG.toInt() -> FileKind.File
        S_IFDIR.toInt() -> FileKind.Directory
        S_IFLNK.toInt() -> FileKind.SymbolicLink
        else -> FileKind.Other
    }
    FileInfo(kind, if (kind == FileKind.File) value.st_size.toLong() else null)
}

internal actual fun nativeCreateDirectory(path: String) {
    if (mkdir(path, 0x1c0.convert()) == 0) return // Application-owned directories: 0700, further restricted by umask.
    // Existing parents can be OS-managed aliases, e.g. /data/user/0 on Android.
    if (errno == EEXIST && posixPathInfo(path, followLinks = true)?.kind == FileKind.Directory) return
    throw fileError("Create directory")
}
internal actual fun nativeDeletePath(path: String): Boolean {
    if (remove(path) == 0) return true
    if (errno == ENOENT) return false
    throw fileError("Delete path")
}
internal actual fun nativeDirectory(path: String): NativeDirectoryCursor {
    val handle = opendir(path) ?: throw fileError("Open directory")
    return object : NativeDirectoryCursor {
        override fun next(): DirectoryEntry? {
            while (true) {
                set_posix_errno(0)
                val entry = readdir(handle)
                if (entry == null) {
                    if (errno != 0) throw fileError("Read directory")
                    return null
                }
                val name = entry.pointed.d_name.toKString()
                if (name == "." || name == "..") continue
                val info = nativePathInfo("$path/$name") ?: continue // Removed concurrently.
                return DirectoryEntry(name, info.kind)
            }
        }
        override fun close() { if (closedir(handle) != 0) throw fileError("Close directory") }
    }
}
