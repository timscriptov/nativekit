@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.text

import kotlinx.cinterop.*
import platform.windows.*

private class WindowsTextLibrary(private val handle: HMODULE) : TextLibrary {
    override fun symbol(name: String): COpaquePointer {
        val lookup = GetProcAddress(handle, "nk_runtime_lookup")
            ?.reinterpret<CFunction<(CPointer<ByteVar>, ULong) -> COpaquePointer?>>()
        if (lookup != null) {
            val version = checkNotNull(GetProcAddress(handle, "nk_runtime_abi_version"))
                .reinterpret<CFunction<() -> UInt>>()
            check(version() == 1u) { "Unsupported NativeKit runtime ABI" }
            val bytes = name.encodeToByteArray()
            return checkNotNull(bytes.usePinned { lookup(it.addressOf(0), bytes.size.toULong()) }) {
                "Missing text symbol $name"
            }
        }
        return checkNotNull(GetProcAddress(handle, name)?.reinterpret()) { "Missing text symbol $name" }
    }
    override fun close() { check(FreeLibrary(handle) != 0) { "Cannot unload text renderer" } }
}
internal actual fun openTextLibrary(path: String?): TextLibrary = WindowsTextLibrary(checkNotNull(LoadLibraryW(path ?: "nativekit_runtime.dll")) { "Cannot load text renderer (${GetLastError()})" })
