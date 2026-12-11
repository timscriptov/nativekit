@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.storage
import kotlinx.cinterop.*
import platform.windows.*
internal actual fun openSecretDriver(applicationId: String): SecretDriver {
    val handle=memScoped{LoadLibraryW("nativekit_runtime.dll".wcstr.ptr)} ?: throw SecretStoreException(SecretErrorCode.Unavailable,"Native secure storage runtime is unavailable")
    return createNativeSecretDriver(applicationId,object:SecretLibrary{
        override fun symbol(name: String): COpaquePointer {
            val lookup=GetProcAddress(handle,"nk_runtime_lookup")?.reinterpret<CFunction<(CPointer<ByteVar>,ULong)->COpaquePointer?>>()
            if(lookup!=null){val bytes=name.encodeToByteArray();return bytes.usePinned{lookup(it.addressOf(0),bytes.size.toULong())} ?: throw SecretStoreException(SecretErrorCode.Unsupported,"Secure storage runtime capability is unavailable")}
            return GetProcAddress(handle,name)?.reinterpret() ?: throw SecretStoreException(SecretErrorCode.Unsupported,"Secure storage runtime capability is unavailable")
        }
        override fun close(){FreeLibrary(handle)}
    })
}
