@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.rhi

import kotlinx.cinterop.*
import platform.windows.*

private class WindowsWgpuLibrary(private val handle: HMODULE) : WgpuLibrary {
    override fun symbol(name: String): COpaquePointer = checkNotNull(GetProcAddress(handle,name)) { "Missing wgpu symbol $name" }.reinterpret()
    override fun close() { check(FreeLibrary(handle) != 0) { "Cannot unload wgpu renderer" } }
}
internal actual fun openWgpuLibrary(path: String?): WgpuLibrary = WindowsWgpuLibrary(checkNotNull(LoadLibraryW(path ?: "nativekit_renderer.dll")) { "Cannot load wgpu renderer (${GetLastError()})" })
