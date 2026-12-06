@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.zip

import kotlinx.cinterop.COpaquePointer

internal interface ZipLibrary {
    fun symbol(name: String): COpaquePointer
    fun close()
}
internal expect fun openZipLibrary(path: String?): ZipLibrary
