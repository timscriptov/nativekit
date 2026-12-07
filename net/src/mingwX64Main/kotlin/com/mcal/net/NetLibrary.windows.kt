@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.net
import kotlinx.cinterop.*
import platform.windows.*

private class WindowsNetLibrary(private val handle: HMODULE) : NetLibrary {
    override fun symbol(name: String): COpaquePointer {
        GetProcAddress(handle, name)?.reinterpret<ByteVar>()?.let { return it }
        val lookup = GetProcAddress(handle, "nk_runtime_lookup")?.reinterpret<CFunction<(CPointer<ByteVar>, ULong) -> COpaquePointer?>>()
        if (lookup != null) {
            val bytes = name.encodeToByteArray()
            bytes.usePinned { lookup(it.addressOf(0), bytes.size.toULong()) }?.let { return it }
        }
        throw NetworkException(NetworkFailure.Internal, "Network runtime symbol is missing: $name")
    }
    override fun close() { check(FreeLibrary(handle) != 0) { "Cannot unload network runtime" } }
}
internal actual fun openNetLibrary(): NetLibrary {
    for (name in listOf("nativekit_net.dll", "nativekit_runtime.dll")) {
        val handle = LoadLibraryW(name) ?: continue
        val library = WindowsNetLibrary(handle)
        try { if (library.symbol("nk_net_abi_version").reinterpret<CFunction<() -> UInt>>()() == 1u) return library }
        catch (_: Exception) { }
        library.close()
    }
    throw NetworkException(NetworkFailure.Internal, "NativeKit network runtime is not installed")
}
