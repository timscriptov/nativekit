@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.text

import kotlinx.cinterop.*
import platform.windows.*

private class WindowsTextLibrary(private val handle: HMODULE) : TextLibrary {
    override fun symbol(name: String): COpaquePointer {
        GetProcAddress(handle, name)?.let { return it.reinterpret() }
        val lookup = GetProcAddress(handle, "nk_runtime_lookup")
            ?.reinterpret<CFunction<(CPointer<ByteVar>, ULong) -> COpaquePointer?>>()
        val bytes = name.encodeToByteArray()
        return checkNotNull(lookup?.let { call -> bytes.usePinned { call(it.addressOf(0), bytes.size.toULong()) } }) {
            "Missing text symbol $name"
        }
    }
    override fun close() { check(FreeLibrary(handle) != 0) { "Cannot unload text renderer" } }
}
internal actual fun openTextLibrary(path: String?): TextLibrary = WindowsTextLibrary(checkNotNull(LoadLibraryW(path ?: "nativekit_text.dll")) { "Cannot load text renderer (${GetLastError()})" })
