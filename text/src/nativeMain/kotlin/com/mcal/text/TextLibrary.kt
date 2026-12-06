@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.text

import kotlinx.cinterop.COpaquePointer

internal interface TextLibrary {
    fun symbol(name: String): COpaquePointer
    fun close()
}
internal expect fun openTextLibrary(path: String?): TextLibrary
