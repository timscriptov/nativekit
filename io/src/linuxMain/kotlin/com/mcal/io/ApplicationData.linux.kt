@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.io

import kotlinx.cinterop.toKString
import platform.posix.getenv

internal actual fun applicationDataRoot(): String {
    val configured = getenv("XDG_DATA_HOME")?.toKString()
    if (configured?.startsWith('/') == true) return configured
    val home = getenv("HOME")?.toKString()?.takeIf { it.startsWith('/') }
        ?: throw StorageUnavailableException("An absolute HOME or XDG_DATA_HOME directory is required")
    return "$home/.local/share"
}
