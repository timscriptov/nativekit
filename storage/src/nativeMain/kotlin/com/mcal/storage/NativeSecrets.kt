@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.storage

import kotlinx.cinterop.*
import kotlinx.coroutines.*

internal actual fun secretIoDispatcher(): CoroutineDispatcher = Dispatchers.IO
internal actual suspend fun platformSecretStore(applicationId: String): SecretStore = OwnedSecretStore(openSecretDriver(applicationId))
internal expect fun openSecretDriver(applicationId: String): SecretDriver
internal interface SecretLibrary { fun symbol(name: String): COpaquePointer; fun close() }
internal class NativeSecretDriver(private val applicationId: String,private val library: SecretLibrary) : SecretDriver {
    private val version=library.symbol("nk_storage_secret_abi_version").reinterpret<CFunction<()->UInt>>()
    private val kind=library.symbol("nk_storage_secret_backend").reinterpret<CFunction<()->UInt>>()
    private val read=library.symbol("nk_storage_secret_get").reinterpret<CFunction<(CPointer<ByteVar>,ULong,CPointer<ByteVar>,ULong,CPointer<ByteVar>,ULong,CPointer<ULongVar>)->Int>>()
    private val write=library.symbol("nk_storage_secret_set").reinterpret<CFunction<(CPointer<ByteVar>,ULong,CPointer<ByteVar>,ULong,CPointer<ByteVar>,ULong)->Int>>()
    private val delete=library.symbol("nk_storage_secret_delete").reinterpret<CFunction<(CPointer<ByteVar>,ULong,CPointer<ByteVar>,ULong)->Int>>()
    private val error=library.symbol("nk_storage_secret_copy_error").reinterpret<CFunction<(CPointer<ByteVar>,ULong)->ULong>>()
    init { if(version()!=1u)throw SecretStoreException(SecretErrorCode.Unsupported,"Unsupported secure storage ABI") }
    override val backend: SecretBackend = when(kind()){1u->SecretBackend.AppleKeychain;2u->SecretBackend.WindowsCredentialManager;3u->SecretBackend.LinuxSecretService;else->SecretBackend.Unsupported}
    private fun failure(status: Int) {
        if(status==0 || status==1)return
        val bytes=ByteArray(512);val length=bytes.usePinned{error(it.addressOf(0),bytes.size.toULong())}.coerceAtMost(512uL).toInt()
        val code=when(status){2->SecretErrorCode.Unsupported;3->SecretErrorCode.Unavailable;4->SecretErrorCode.Locked;5->SecretErrorCode.PermissionDenied;6->SecretErrorCode.Corrupt;7->SecretErrorCode.Limit;else->SecretErrorCode.Platform}
        throw SecretStoreException(code,bytes.decodeToString(0,length).ifEmpty{"OS secure storage failed"})
    }
    private inline fun <T> entry(key: String, block: (CPointer<ByteVar>,ULong,CPointer<ByteVar>,ULong)->T): T {
        val app=applicationId.encodeToByteArray();val name=key.encodeToByteArray()
        return app.usePinned{a->name.usePinned{k->block(a.addressOf(0),app.size.toULong(),k.addressOf(0),name.size.toULong())}}
    }
    override fun available() { get("__nativekit_availability_probe_v1__")?.fill(0) }
    override fun get(key: String): ByteArray? = entry(key){a,al,k,kl->memScoped{
        val output=ByteArray(2048);val size=alloc<ULongVar>();size.value=0u
        try{val status=output.usePinned{read(a,al,k,kl,it.addressOf(0),2048u,size.ptr)};failure(status)
            if(status==1)null else {if(size.value>2048uL)throw SecretStoreException(SecretErrorCode.Limit,"OS secret exceeds supported limit");output.copyOf(size.value.toInt())}
        }finally{output.fill(0)}
    }}
    override fun put(key: String,value: ByteArray) { entry(key){a,al,k,kl->val nonempty=if(value.isEmpty())byteArrayOf(0)else value;nonempty.usePinned{failure(write(a,al,k,kl,it.addressOf(0),value.size.toULong()))}} }
    override fun remove(key: String): Boolean = entry(key){a,al,k,kl->val result=delete(a,al,k,kl);failure(result);result==0}
    override fun close() { library.close() }
}
internal fun createNativeSecretDriver(applicationId: String,library: SecretLibrary): SecretDriver = try{NativeSecretDriver(applicationId,library)}catch(error: Throwable){library.close();throw error}
