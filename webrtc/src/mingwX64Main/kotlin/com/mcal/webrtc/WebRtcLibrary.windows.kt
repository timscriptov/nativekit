@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.webrtc
import kotlinx.cinterop.*
import platform.windows.*
private class WindowsRtcLibrary(private val handle: HMODULE): WebRtcLibrary {
    override fun symbol(name: String): COpaquePointer {
        GetProcAddress(handle,name)?.reinterpret<ByteVar>()?.let{return it}
        val lookup=GetProcAddress(handle,"nk_runtime_lookup")?.reinterpret<CFunction<(CPointer<ByteVar>,ULong)->COpaquePointer?>>()
        if(lookup!=null){val bytes=name.encodeToByteArray();bytes.usePinned{lookup(it.addressOf(0),bytes.size.toULong())}?.let{return it}}
        throw rtcError("Unavailable","Native WebRTC symbol missing: $name")
    }
}
private val loaded: WebRtcLibrary by lazy {
    var result: WebRtcLibrary?=null
    for(name in listOf("nativekit_runtime.dll","nativekit_webrtc.dll")){
        val handle=LoadLibraryW(name)?:continue;val library=WindowsRtcLibrary(handle)
        try{if(library.symbol("nk_webrtc_abi_version").reinterpret<CFunction<()->UInt>>()()==1u){result=library;break}}catch(_: Exception){}
        FreeLibrary(handle)
    }
    result?:throw rtcError("Unavailable","NativeKit WebRTC source-built transport is not installed")
}
internal actual fun webRtcLibrary(): WebRtcLibrary = loaded
