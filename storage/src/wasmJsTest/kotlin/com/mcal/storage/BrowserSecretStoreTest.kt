package com.mcal.storage
import kotlinx.coroutines.test.runTest
import kotlin.test.*
class BrowserSecretStoreTest {
    @Test fun neverClaimsWebCryptoOrOriginStorageIsAnOsVault()=runTest {
        val secrets=SecretStore.open("com.nativekit.storage.test")
        try {assertEquals(SecretBackend.Unsupported,secrets.backend)
            val error=assertFailsWith<SecretStoreException>{secrets.put("key",byteArrayOf(42))};assertEquals(SecretErrorCode.Unsupported,error.code)
            assertEquals(SecretErrorCode.Unsupported,assertFailsWith<SecretStoreException>{secrets.checkAvailable()}.code)
        }finally{secrets.close()}
    }
}
