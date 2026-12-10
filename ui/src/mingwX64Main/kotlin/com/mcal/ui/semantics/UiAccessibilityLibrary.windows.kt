@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.ui.semantics

import kotlinx.cinterop.*
import platform.windows.*
import kotlin.native.concurrent.ThreadLocal

@ThreadLocal private val libraries = mutableMapOf<String, HMODULE>()
internal actual fun a11ySymbol(path: String?, name: String): COpaquePointer {
    val libraryName=path ?: "nativekit_runtime.dll"
    val library=libraries.getOrPut(libraryName) { checkNotNull(LoadLibraryW(libraryName)) { "Cannot load accessibility runtime (${GetLastError()})" } }
    val lookup=GetProcAddress(library,"nk_runtime_lookup")?.reinterpret<CFunction<(CPointer<ByteVar>,ULong)->COpaquePointer?>>()
    if(lookup!=null) {
        val version=checkNotNull(GetProcAddress(library,"nk_runtime_abi_version")).reinterpret<CFunction<()->UInt>>()
        check(version()==1u) { "Unsupported NativeKit runtime ABI" }
        val bytes=name.encodeToByteArray()
        return checkNotNull(bytes.usePinned { lookup(it.addressOf(0),bytes.size.toULong()) }) { "Missing accessibility symbol $name" }
    }
    return checkNotNull(GetProcAddress(library,name)?.reinterpret()) { "Missing accessibility symbol $name" }
}
