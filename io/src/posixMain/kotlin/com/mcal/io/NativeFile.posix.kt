@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.io

import kotlinx.cinterop.*
import platform.posix.*

internal actual fun nativeOpenFile(path: String, mode: String): CPointer<FILE>? {
    val flags = when (mode) { "rb" -> O_RDONLY; "r+b" -> O_RDWR; "w+b" -> O_RDWR or O_CREAT or O_TRUNC; else -> error("Unknown file mode") }
    // Atomically prevent descriptors leaking into a concurrently spawned child process.
    val fd = open(path, flags or O_CLOEXEC, 0x1b6)
    if (fd < 0) return null
    val file = fdopen(fd, mode)
    if (file == null) { val failure = fileError("Open file stream"); close(fd); throw failure }
    return file
}
internal actual fun nativeSeekFile(file: CPointer<FILE>, position: Long) {
    if (fseeko(file, position.convert(), SEEK_SET) != 0) throw fileError("Seek file")
}
internal actual fun nativeFileSize(file: CPointer<FILE>): Long {
    if (fseeko(file, 0, SEEK_END) != 0) throw fileError("Seek file end")
    val size = ftello(file).toLong()
    if (size < 0) throw fileError("Read file size")
    return size
}
internal actual fun nativeResizeFile(file: CPointer<FILE>, size: Long) {
    if (ftruncate(fileno(file), size.convert()) != 0) throw fileError("Resize file")
}
