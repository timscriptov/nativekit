@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.qr

import kotlinx.cinterop.COpaquePointer

internal interface QrLibrary {
    fun symbol(name: String): COpaquePointer
    fun close()
}
internal expect fun openQrLibrary(path: String?): QrLibrary
