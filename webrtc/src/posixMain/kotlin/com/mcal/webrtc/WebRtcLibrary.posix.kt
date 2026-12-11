@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class,kotlin.experimental.ExperimentalNativeApi::class)
package com.mcal.webrtc
import kotlinx.cinterop.*
import platform.posix.*
import kotlin.native.OsFamily
import kotlin.native.Platform
private class PosixRtcLibrary(private val handle: COpaquePointer): WebRtcLibrary {
    override fun symbol(name: String): COpaquePointer {
        dlsym(handle,name)?.let{return it}
        val lookup=dlsym(handle,"nk_runtime_lookup")?.reinterpret<CFunction<(CPointer<ByteVar>,ULong)->COpaquePointer?>>()
        if(lookup!=null){val bytes=name.encodeToByteArray();bytes.usePinned{lookup(it.addressOf(0),bytes.size.toULong())}?.let{return it}}
        throw rtcError("Unavailable","Native WebRTC symbol missing: $name")
    }
}
private val loaded: WebRtcLibrary by lazy {
    val apple=Platform.osFamily==OsFamily.IOS||Platform.osFamily==OsFamily.MACOSX
    val names=if(apple)listOf(null,"libnativekit_runtime.dylib","libnativekit_webrtc.dylib")else listOf(null,"libnativekit_runtime.so","libnativekit_webrtc.so")
    var result: WebRtcLibrary?=null
    for(name in names){val handle=dlopen(name,RTLD_NOW or RTLD_LOCAL)?:continue;val library=PosixRtcLibrary(handle)
        try{if(library.symbol("nk_webrtc_abi_version").reinterpret<CFunction<()->UInt>>()()==1u){result=library;break}}catch(_: Exception){}
        dlclose(handle)
    }
    result?:throw rtcError("Unavailable","NativeKit WebRTC source-built transport is not installed")
}
internal actual fun webRtcLibrary(): WebRtcLibrary = loaded
