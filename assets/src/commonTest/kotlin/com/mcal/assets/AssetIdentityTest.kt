package com.mcal.assets

import com.mcal.net.HttpHeaders
import kotlin.test.*

class AssetIdentityTest {
    @Test fun bytesAreSnapshots() {
        val source = byteArrayOf(1, 2)
        val value = AssetBytes(source)
        source[0] = 9
        val copy = value.copy()
        copy[1] = 9
        assertContentEquals(byteArrayOf(1, 2), value.copy())
    }
    @Test fun identitiesIncludeEveryHeaderAndCredentialPartition() {
        fun source(partition: String?, token: String) = AssetSource.Network(
            "https://example.test/a", HttpHeaders(listOf("Authorization" to token)), partition)
        assertNull(identity(source(null, "one")))
        assertNotEquals(identity(source("account-a", "one")), identity(source("account-b", "one")))
        assertNotEquals(identity(source("account-a", "one")), identity(source("account-a", "two")))
        assertEquals(identity(source("account-a", "one")), identity(source("account-a", "one")))
    }
    @Test fun fileCacheRequiresRevision() {
        assertNull(identity(AssetSource.File("photo.png")))
        assertNotEquals(identity(AssetSource.File("photo.png", "1")), identity(AssetSource.File("photo.png", "2")))
    }
}
