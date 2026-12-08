@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.media
import kotlinx.cinterop.*
import platform.windows.*

private class WindowsMediaLibrary(private val handle: HMODULE) : MediaLibrary {
    override fun symbol(name: String): COpaquePointer {
        GetProcAddress(handle, name)?.reinterpret<ByteVar>()?.let { return it }
        val lookup = GetProcAddress(handle, "nk_runtime_lookup")?.reinterpret<CFunction<(CPointer<ByteVar>, ULong) -> COpaquePointer?>>()
        if (lookup != null) { val bytes = name.encodeToByteArray(); bytes.usePinned { lookup(it.addressOf(0), bytes.size.toULong()) }?.let { return it } }
        throw MediaException(MediaFailure.Internal, "Media driver symbol is missing: $name")
    }
    override fun close() { check(FreeLibrary(handle) != 0) { "Cannot unload media driver" } }
}
internal actual fun openMediaLibrary(): MediaLibrary {
    for (name in listOf("nativekit_runtime.dll", "nativekit_media.dll")) {
        val handle = LoadLibraryW(name) ?: continue
        val library = WindowsMediaLibrary(handle)
        try { if (library.symbol("nk_media_abi_version").reinterpret<CFunction<() -> UInt>>()() == 1u) return library } catch (_: Exception) { }
        library.close()
    }
    throw MediaException(MediaFailure.Internal, "NativeKit media driver is not installed")
}
