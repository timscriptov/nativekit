@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.rhi

import kotlinx.cinterop.*
import platform.windows.*

internal actual class WgpuLibrary private constructor(private val handle: HMODULE) {
    actual fun symbol(name: String): COpaquePointer = checkNotNull(GetProcAddress(handle,name)) { "Missing wgpu symbol $name" }.reinterpret()
    actual fun close() { check(FreeLibrary(handle) != 0) { "Cannot unload wgpu renderer" } }
    actual companion object {
        actual fun open(path: String?): WgpuLibrary = WgpuLibrary(checkNotNull(LoadLibraryW(path ?: "nativekit_renderer.dll")) { "Cannot load wgpu renderer (${GetLastError()})" })
    }
}
