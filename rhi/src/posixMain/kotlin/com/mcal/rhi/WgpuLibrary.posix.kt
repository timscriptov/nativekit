@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)
package com.mcal.rhi

import kotlinx.cinterop.*
import platform.posix.*
import kotlin.native.OsFamily
import kotlin.native.Platform

private class PosixWgpuLibrary(private val handle: COpaquePointer) : WgpuLibrary {
    override fun symbol(name: String): COpaquePointer = checkNotNull(dlsym(handle,name)) { "Missing wgpu symbol $name" }
    override fun close() { check(dlclose(handle) == 0) { "Cannot unload wgpu renderer" } }
}
internal actual fun openWgpuLibrary(path: String?): WgpuLibrary {
    val name = path ?: if (Platform.osFamily == OsFamily.IOS || Platform.osFamily == OsFamily.MACOSX) null else "libnativekit_renderer.so"
    return PosixWgpuLibrary(checkNotNull(dlopen(name,RTLD_NOW or RTLD_LOCAL)) { dlerror()?.toKString() ?: "Cannot load wgpu renderer" })
}
