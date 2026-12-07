@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)
package com.mcal.net
import kotlinx.cinterop.*
import platform.posix.*
import kotlin.native.OsFamily
import kotlin.native.Platform

private class PosixNetLibrary(private val handle: COpaquePointer) : NetLibrary {
    override fun symbol(name: String): COpaquePointer {
        dlsym(handle, name)?.let { return it }
        val lookup = dlsym(handle, "nk_runtime_lookup")?.reinterpret<CFunction<(CPointer<ByteVar>, ULong) -> COpaquePointer?>>()
        if (lookup != null) {
            val bytes = name.encodeToByteArray()
            bytes.usePinned { lookup(it.addressOf(0), bytes.size.toULong()) }?.let { return it }
        }
        throw NetworkException(NetworkFailure.Internal, "Network runtime symbol is missing: $name")
    }
    override fun close() { check(dlclose(handle) == 0) { "Cannot unload network runtime" } }
}
internal actual fun openNetLibrary(): NetLibrary {
    val apple = Platform.osFamily == OsFamily.IOS || Platform.osFamily == OsFamily.MACOSX
    val names = if (apple) listOf(null, "libnativekit_net.dylib", "libnativekit_runtime.dylib")
        else listOf("libnativekit_net.so", "libnativekit_runtime.so")
    for (name in names) {
        val handle = dlopen(name, RTLD_NOW or RTLD_LOCAL) ?: continue
        val library = PosixNetLibrary(handle)
        try { if (library.symbol("nk_net_abi_version").reinterpret<CFunction<() -> UInt>>()() == 1u) return library }
        catch (_: Exception) { }
        library.close()
    }
    throw NetworkException(NetworkFailure.Internal, "NativeKit network runtime is not installed")
}
