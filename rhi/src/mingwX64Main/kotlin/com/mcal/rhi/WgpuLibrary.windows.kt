@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.rhi

import kotlinx.cinterop.*
import platform.windows.*

private class WindowsWgpuLibrary(private val handle: HMODULE) : WgpuLibrary {
    override fun symbol(name: String): COpaquePointer {
        val lookup = GetProcAddress(handle, "nk_runtime_lookup")
            ?.reinterpret<CFunction<(CPointer<ByteVar>, ULong) -> COpaquePointer?>>()
        if (lookup != null) {
            val version = checkNotNull(GetProcAddress(handle, "nk_runtime_abi_version"))
                .reinterpret<CFunction<() -> UInt>>()
            check(version() == 1u) { "Unsupported NativeKit runtime ABI" }
            val bytes = name.encodeToByteArray()
            return checkNotNull(bytes.usePinned { lookup(it.addressOf(0), bytes.size.toULong()) }) {
                "Missing wgpu symbol $name"
            }
        }
        return checkNotNull(GetProcAddress(handle, name)?.reinterpret()) { "Missing wgpu symbol $name" }
    }
    override fun close() { check(FreeLibrary(handle) != 0) { "Cannot unload wgpu renderer" } }
}
internal actual fun openWgpuLibrary(path: String?): WgpuLibrary = WindowsWgpuLibrary(checkNotNull(LoadLibraryW(path ?: "nativekit_renderer.dll")) { "Cannot load wgpu renderer (${GetLastError()})" })
