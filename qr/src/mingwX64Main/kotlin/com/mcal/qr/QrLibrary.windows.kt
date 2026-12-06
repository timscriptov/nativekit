@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.qr

import kotlinx.cinterop.*
import platform.windows.*

private class WindowsQrLibrary(private val handle: HMODULE) : QrLibrary {
    override fun symbol(name: String): COpaquePointer {
        val lookup = GetProcAddress(handle, "nk_runtime_lookup")
            ?.reinterpret<CFunction<(CPointer<ByteVar>, ULong) -> COpaquePointer?>>()
        if (lookup != null) {
            val version = checkNotNull(GetProcAddress(handle, "nk_runtime_abi_version")).reinterpret<CFunction<() -> UInt>>()
            check(version() == 1u) { "Unsupported NativeKit runtime ABI" }
            val bytes = name.encodeToByteArray()
            return checkNotNull(bytes.usePinned { lookup(it.addressOf(0), bytes.size.toULong()) }) { "Missing QR symbol $name" }
        }
        return checkNotNull(GetProcAddress(handle, name)?.reinterpret()) { "Missing QR symbol $name" }
    }
    override fun close() { check(FreeLibrary(handle) != 0) { "Cannot unload QR library" } }
}
internal actual fun openQrLibrary(path: String?): QrLibrary = WindowsQrLibrary(checkNotNull(LoadLibraryW(path ?: "nativekit_runtime.dll")) { "Cannot load QR library (${GetLastError()})" })
