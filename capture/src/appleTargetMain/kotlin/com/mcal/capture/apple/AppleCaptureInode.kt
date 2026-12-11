@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.capture.apple

import kotlinx.cinterop.*
import platform.posix.stat

internal actual fun captureOutputInode(info: COpaquePointer): ULong =
    info.reinterpret<stat>().pointed.st_ino.toULong()
