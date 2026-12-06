@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.text

import kotlinx.cinterop.*
import platform.windows.*

private class WindowsTextLibrary(private val handle: HMODULE) : TextLibrary {
    override fun symbol(name: String): COpaquePointer = checkNotNull(GetProcAddress(handle,name)) { "Missing text symbol $name" }.reinterpret()
    override fun close() { check(FreeLibrary(handle) != 0) { "Cannot unload text renderer" } }
}
internal actual fun openTextLibrary(path: String?): TextLibrary = WindowsTextLibrary(checkNotNull(LoadLibraryW(path ?: "nativekit_text.dll")) { "Cannot load text renderer (${GetLastError()})" })
