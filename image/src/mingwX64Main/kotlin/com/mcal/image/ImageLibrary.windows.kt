@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.image

import kotlinx.cinterop.*
import platform.windows.*

private class WindowsImageLibrary(private val handle: HMODULE) : ImageLibrary {
    override fun symbol(name: String): COpaquePointer {
        val lookup = GetProcAddress(handle, "nk_runtime_lookup")
            ?.reinterpret<CFunction<(CPointer<ByteVar>, ULong) -> COpaquePointer?>>()
        if (lookup != null) {
            val version = checkNotNull(GetProcAddress(handle, "nk_runtime_abi_version"))
                .reinterpret<CFunction<() -> UInt>>()
            check(version() == 1u) { "Unsupported NativeKit runtime ABI" }
            val bytes = name.encodeToByteArray()
            return checkNotNull(bytes.usePinned { lookup(it.addressOf(0), bytes.size.toULong()) }) {
                "Missing image symbol $name"
            }
        }
        return checkNotNull(GetProcAddress(handle, name)?.reinterpret()) { "Missing image symbol $name" }
    }
    override fun close() { check(FreeLibrary(handle) != 0) { "Cannot unload image decoder" } }
}
internal actual fun openImageLibrary(path: String?): ImageLibrary = WindowsImageLibrary(checkNotNull(LoadLibraryW(path ?: "nativekit_runtime.dll")) { "Cannot load image decoder (${GetLastError()})" })
internal actual fun configuredImageLibrary():String? = memScoped {
    for(name in listOf("NATIVEKIT_RUNTIME_LIBRARY","NATIVEKIT_IMAGE_LIBRARY")) {
        val count=GetEnvironmentVariableW(name.wcstr.ptr,null,0u)
        if(count==0u)continue
        val buffer=allocArray<UShortVar>(count.toInt())
        val written=GetEnvironmentVariableW(name.wcstr.ptr,buffer,count)
        check(written>0u && written<count){"Cannot read text library path"}
        return@memScoped buffer.toKStringFromUtf16()
    }
    null
}
