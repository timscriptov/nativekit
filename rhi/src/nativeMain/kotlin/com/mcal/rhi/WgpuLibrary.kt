@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.rhi

import kotlinx.cinterop.COpaquePointer

internal interface WgpuLibrary {
    fun symbol(name: String): COpaquePointer
    fun close()
}
internal expect fun openWgpuLibrary(path: String?): WgpuLibrary
