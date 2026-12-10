@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.io

import kotlinx.cinterop.*
import platform.posix.stat

internal actual fun unixInode(info: COpaquePointer): ULong =
    info.reinterpret<stat>().pointed.st_ino.toULong()
