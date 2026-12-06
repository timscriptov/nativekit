@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.io

import kotlinx.cinterop.*
import platform.posix.*

internal actual fun nativeOpenFile(path: String, mode: String): CPointer<FILE>? = memScoped {
    // N prevents inherited file descriptors; the wide API preserves non-ASCII paths.
    _wfopen(path.wcstr.ptr, (mode + "N").wcstr.ptr)
}
internal actual fun nativeSeekFile(file: CPointer<FILE>, position: Long) {
    if (_fseeki64(file, position, SEEK_SET) != 0) throw fileError("Seek file")
}
internal actual fun nativeFileSize(file: CPointer<FILE>): Long {
    if (_fseeki64(file, 0, SEEK_END) != 0) throw fileError("Seek file end")
    val size = _ftelli64(file)
    if (size < 0) throw fileError("Read file size")
    return size
}
internal actual fun nativeResizeFile(file: CPointer<FILE>, size: Long) {
    if (_chsize_s(_fileno(file), size) != 0) throw fileError("Resize file")
}
