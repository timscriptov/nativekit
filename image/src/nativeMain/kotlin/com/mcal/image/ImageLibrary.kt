@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.image

import kotlinx.cinterop.COpaquePointer

internal interface ImageLibrary {
    fun symbol(name: String): COpaquePointer
    fun close()
}
internal expect fun openImageLibrary(path: String?): ImageLibrary
internal expect fun configuredImageLibrary(): String?
