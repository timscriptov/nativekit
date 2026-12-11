@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class,kotlin.experimental.ExperimentalNativeApi::class)
package com.mcal.storage
import kotlinx.cinterop.*
import platform.posix.*
import kotlin.native.Platform
import kotlin.native.OsFamily
internal fun openPosixSecretDriver(applicationId: String): SecretDriver {
    val handle=dlopen(if(Platform.osFamily==OsFamily.LINUX)"libnativekit_runtime.so" else null,RTLD_NOW or RTLD_LOCAL)
        ?: throw SecretStoreException(SecretErrorCode.Unavailable,"Native secure storage runtime is unavailable")
    return createNativeSecretDriver(applicationId,object:SecretLibrary{
        override fun symbol(name: String): COpaquePointer {
            val lookup=dlsym(handle,"nk_runtime_lookup")?.reinterpret<CFunction<(CPointer<ByteVar>,ULong)->COpaquePointer?>>()
            if(lookup!=null){val bytes=name.encodeToByteArray();return bytes.usePinned{lookup(it.addressOf(0),bytes.size.toULong())} ?: throw SecretStoreException(SecretErrorCode.Unsupported,"Secure storage runtime capability is unavailable")}
            return dlsym(handle,name) ?: throw SecretStoreException(SecretErrorCode.Unsupported,"Secure storage runtime capability is unavailable")
        }
        override fun close(){dlclose(handle)}
    })
}
