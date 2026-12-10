package com.mcal.storage
import kotlinx.coroutines.*
internal actual fun secretIoDispatcher(): CoroutineDispatcher = Dispatchers.Default
internal actual suspend fun platformSecretStore(applicationId: String): SecretStore = OwnedSecretStore(object:SecretDriver {
    override val backend=SecretBackend.Unsupported
    private fun unavailable():Nothing=throw SecretStoreException(SecretErrorCode.Unsupported,"Browsers expose no portable OS-backed vault; OPFS/IndexedDB/WebCrypto do not provide this guarantee")
    override fun available(){unavailable()}
    override fun get(key:String):ByteArray?=unavailable()
    override fun put(key:String,value:ByteArray){unavailable()}
    override fun remove(key:String):Boolean=unavailable()
    override fun close(){}
})
