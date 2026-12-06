@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.zip

import kotlinx.cinterop.*
import platform.windows.*

private class WindowsZipLibrary(private val handle: HMODULE) : ZipLibrary {
    override fun symbol(name: String): COpaquePointer {
        val lookup = GetProcAddress(handle, "nk_runtime_lookup")
            ?.reinterpret<CFunction<(CPointer<ByteVar>, ULong) -> COpaquePointer?>>()
        if (lookup != null) {
            val version = checkNotNull(GetProcAddress(handle, "nk_runtime_abi_version")).reinterpret<CFunction<() -> UInt>>()
            check(version() == 1u) { "Unsupported NativeKit runtime ABI" }
            val bytes = name.encodeToByteArray()
            return checkNotNull(bytes.usePinned { lookup(it.addressOf(0), bytes.size.toULong()) }) { "Missing ZIP symbol $name" }
        }
        return checkNotNull(GetProcAddress(handle, name)?.reinterpret()) { "Missing ZIP symbol $name" }
    }
    override fun close() { check(FreeLibrary(handle) != 0) { "Cannot unload ZIP library" } }
}
internal actual fun openZipLibrary(path: String?): ZipLibrary = WindowsZipLibrary(checkNotNull(LoadLibraryW(path ?: "nativekit_runtime.dll")) { "Cannot load ZIP library (${GetLastError()})" })
