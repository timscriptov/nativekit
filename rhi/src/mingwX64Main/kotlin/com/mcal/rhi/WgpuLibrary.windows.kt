@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.rhi

import kotlinx.cinterop.*
import platform.windows.*

private class WindowsWgpuLibrary(private val handle: HMODULE) : WgpuLibrary {
    override fun symbol(name: String): COpaquePointer {
        GetProcAddress(handle, name)?.let { return it.reinterpret() }
        val lookup = GetProcAddress(handle, "nk_runtime_lookup")
            ?.reinterpret<CFunction<(CPointer<ByteVar>, ULong) -> COpaquePointer?>>()
        val bytes = name.encodeToByteArray()
        return checkNotNull(lookup?.let { call -> bytes.usePinned { call(it.addressOf(0), bytes.size.toULong()) } }) {
            "Missing wgpu symbol $name"
        }
    }
    override fun close() { check(FreeLibrary(handle) != 0) { "Cannot unload wgpu renderer" } }
}
internal actual fun openWgpuLibrary(path: String?): WgpuLibrary = WindowsWgpuLibrary(checkNotNull(LoadLibraryW(path ?: "nativekit_renderer.dll")) { "Cannot load wgpu renderer (${GetLastError()})" })
