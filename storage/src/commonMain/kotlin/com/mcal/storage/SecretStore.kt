@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.mcal.storage

import com.mcal.io.IoResource
import kotlinx.coroutines.*
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

public enum class SecretBackend { AppleKeychain, WindowsCredentialManager, LinuxSecretService, AndroidKeystore, Unsupported }
public enum class SecretErrorCode { Unsupported, Unavailable, Locked, PermissionDenied, Corrupt, Limit, Platform }
public class SecretStoreException(public val code: SecretErrorCode, message: String) : StorageException(message)

/** OS-vault backed secrets (at most 2048 bytes each). This does not claim hardware-backed keys,
 * cross-app isolation within one OS user, or defense against code already running inside the app.
 * Browser storage has no portable OS vault and explicitly reports Unsupported.
 */
public abstract class SecretStore : IoResource {
    public abstract val backend: SecretBackend
    public abstract suspend fun checkAvailable()
    public abstract suspend fun get(key: String): ByteArray?
    public abstract suspend fun put(key: String, value: ByteArray)
    public abstract suspend fun remove(key: String): Boolean
    public companion object {
        public suspend fun open(applicationId: String): SecretStore {
            require(applicationId.length in 1..128 && applicationId.matches(Regex("[A-Za-z][A-Za-z0-9._-]*")))
            return platformSecretStore(applicationId)
        }
    }
}
internal expect suspend fun platformSecretStore(applicationId: String): SecretStore
internal interface SecretDriver {
    val backend: SecretBackend
    fun available()
    fun get(key: String): ByteArray?
    fun put(key: String, value: ByteArray)
    fun remove(key: String): Boolean
    fun close()
}
internal class OwnedSecretStore(private val driver: SecretDriver) : SecretStore() {
    override val backend: SecretBackend = driver.backend
    private val job=SupervisorJob();private val scope=CoroutineScope(job);private val lock=Mutex();private val closed=atomic(false);private val pending=atomic(0)
    private suspend fun <T> operation(block: () -> T): T {
        check(!closed.value){"Secret store is closed"}
        if(pending.incrementAndGet()>32){pending.decrementAndGet();throw SecretStoreException(SecretErrorCode.Limit,"Too many pending secret operations")}
        val task=scope.async(secretIoDispatcher(),start=CoroutineStart.ATOMIC) { currentCoroutineContext().ensureActive();lock.withLock{check(!closed.value);block()} }
        try{return task.await()}finally{withContext(NonCancellable){task.cancelAndJoin()};pending.decrementAndGet()}
    }
    private fun key(value: String) { require(value.length in 1..256);require(value.encodeToByteArray(throwOnInvalidSequence=true).size in 1..256 && '\u0000' !in value) }
    override suspend fun checkAvailable() { operation{driver.available()} }
    override suspend fun get(key: String): ByteArray? { key(key);return operation{driver.get(key)} }
    override suspend fun put(key: String, value: ByteArray) { key(key);if(value.size>2048)throw SecretStoreException(SecretErrorCode.Limit,"Secret exceeds 2048 bytes");val owned=value.copyOf();try{operation{driver.put(key,owned)}}finally{owned.fill(0)} }
    override suspend fun remove(key: String): Boolean { key(key);return operation{driver.remove(key)} }
    override suspend fun close() { withContext(NonCancellable) {
        closed.value=true;job.cancelAndJoin();lock.withLock{if(!driverClosed){driverClosed=true;driver.close()}}
    } }
    private var driverClosed=false
}
internal expect fun secretIoDispatcher(): CoroutineDispatcher
