@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)
package com.mcal.rhi

import kotlinx.cinterop.*
import platform.posix.*
import kotlin.native.OsFamily
import kotlin.native.Platform

private class PosixWgpuLibrary(private val handle: COpaquePointer) : WgpuLibrary {
    override fun symbol(name: String): COpaquePointer {
        val lookup = dlsym(handle, "nk_runtime_lookup")
            ?.reinterpret<CFunction<(CPointer<ByteVar>, ULong) -> COpaquePointer?>>()
        if (lookup != null) {
            val version = checkNotNull(dlsym(handle, "nk_runtime_abi_version"))
                .reinterpret<CFunction<() -> UInt>>()
            check(version() == 1u) { "Unsupported NativeKit runtime ABI" }
            val bytes = name.encodeToByteArray()
            return checkNotNull(bytes.usePinned { lookup(it.addressOf(0), bytes.size.toULong()) }) {
                "Missing wgpu symbol $name"
            }
        }
        return checkNotNull(dlsym(handle, name)) { "Missing wgpu symbol $name" }
    }
    override fun close() { check(dlclose(handle) == 0) { "Cannot unload wgpu renderer" } }
}
internal actual fun openWgpuLibrary(path: String?): WgpuLibrary {
    val name = path ?: if (Platform.osFamily == OsFamily.IOS || Platform.osFamily == OsFamily.MACOSX) null else "libnativekit_renderer.so"
    return PosixWgpuLibrary(checkNotNull(dlopen(name,RTLD_NOW or RTLD_LOCAL)) { dlerror()?.toKString() ?: "Cannot load wgpu renderer" })
}
