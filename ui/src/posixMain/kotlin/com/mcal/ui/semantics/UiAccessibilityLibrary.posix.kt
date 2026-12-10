@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class,kotlin.experimental.ExperimentalNativeApi::class)
package com.mcal.ui.semantics

import kotlinx.cinterop.*
import platform.posix.*
import kotlin.native.Platform
import kotlin.native.OsFamily
import kotlin.native.concurrent.ThreadLocal

// OS accessibility clients may release retained objects long after a window closes. Pin code,
// not window state, for process lifetime; at most one handle per runtime path/UI owner thread.
@ThreadLocal private val libraries = mutableMapOf<String?, COpaquePointer>()
internal actual fun a11ySymbol(path: String?, name: String): COpaquePointer {
    val configured=path ?: getenv("NATIVEKIT_RUNTIME_LIBRARY")?.toKString()
    val libraryName=configured ?: if(Platform.osFamily==OsFamily.IOS||Platform.osFamily==OsFamily.MACOSX)null else "libnativekit_runtime.so"
    val library=libraries.getOrPut(libraryName) { checkNotNull(dlopen(libraryName,RTLD_NOW or RTLD_LOCAL)) { dlerror()?.toKString() ?: "Cannot load accessibility runtime" } }
    val lookup=dlsym(library,"nk_runtime_lookup")?.reinterpret<CFunction<(CPointer<ByteVar>,ULong)->COpaquePointer?>>()
    if(lookup!=null) {
        val version=checkNotNull(dlsym(library,"nk_runtime_abi_version")).reinterpret<CFunction<()->UInt>>()
        check(version()==1u) { "Unsupported NativeKit runtime ABI" }
        val bytes=name.encodeToByteArray()
        return checkNotNull(bytes.usePinned { lookup(it.addressOf(0),bytes.size.toULong()) }) { "Missing accessibility symbol $name" }
    }
    return checkNotNull(dlsym(library,name)) { "Missing accessibility symbol $name" }
}
