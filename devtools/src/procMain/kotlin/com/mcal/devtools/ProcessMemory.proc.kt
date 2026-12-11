@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.devtools

import kotlinx.cinterop.*
import platform.posix.*

// Compiled separately in Linux and Android groups: their sysconf constants need not share values.
internal actual fun sampleProcessMemory(): ProcessMemorySnapshot {
    val pageSize = sysconf(_SC_PAGESIZE).toLong()
    if (pageSize <= 0) return procMemorySnapshot(null, pageSize)
    val fd = open("/proc/self/statm", O_RDONLY or O_CLOEXEC or O_NOFOLLOW or O_NONBLOCK)
    if (fd < 0) return procMemorySnapshot(null, pageSize)
    try {
        val bytes = ByteArray(maximumStatmBytes + 1)
        var size = 0; var interrupts = 0
        val valid = bytes.usePinned { pinned ->
            while (size < bytes.size) {
                val count = read(fd, pinned.addressOf(size), (bytes.size - size).convert()).toLong()
                if (count < 0) {
                    if (errno == EINTR && ++interrupts <= 8) continue
                    return@usePinned false
                }
                if (count == 0L) return@usePinned true
                if (count > bytes.size - size) return@usePinned false
                size += count.toInt()
            }
            false // Oversized input, including a truncated prefix, is not a valid statm snapshot.
        }
        if (!valid || size > maximumStatmBytes) return procMemorySnapshot(null, pageSize)
        for (index in 0 until size) if (bytes[index] < 0) return procMemorySnapshot(null, pageSize)
        return procMemorySnapshot(bytes.decodeToString(0, size), pageSize)
    } finally { close(fd) }
}
