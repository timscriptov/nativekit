package com.mcal.storage

import kotlinx.coroutines.*
import kotlin.random.Random
import kotlin.test.*

/** Platform-neutral contract; future host gates supply their own runtime and vault checks. */
internal suspend fun exerciseSecretStore(expectedBackend: SecretBackend, verifyRuntime: () -> Unit) = coroutineScope {
    val application = "com.nativekit.secret.test.x" + Random.nextLong().toULong().toString(16)
    val keys = listOf("binary", "empty", "pending")
    var store: SecretStore? = null
    try {
        val first = SecretStore.open(application); store = first
        verifyRuntime()
        assertEquals(expectedBackend, first.backend)
        first.checkAvailable()
        assertNull(first.get(keys[0]))
        val value = byteArrayOf(0, 1, 127, -128, -1, 0, 42)
        first.put(keys[0], value); first.put(keys[1], byteArrayOf())
        assertContentEquals(value, first.get(keys[0])); assertContentEquals(byteArrayOf(), first.get(keys[1]))
        first.closeAndJoin(); first.closeAndJoin()
        assertFailsWith<IllegalStateException> { first.get(keys[0]) }
        val reopened = SecretStore.open(application); store = reopened
        assertContentEquals(value, reopened.get(keys[0])); assertContentEquals(byteArrayOf(), reopened.get(keys[1]))
        assertTrue(reopened.remove(keys[0])); assertFalse(reopened.remove(keys[0]))
        assertTrue(reopened.remove(keys[1])); assertNull(reopened.get(keys[1]))
        val pending = launch(start = CoroutineStart.UNDISPATCHED) {
            try { reopened.put(keys[2], value) } catch (_: CancellationException) {} catch (_: IllegalStateException) {}
        }
        reopened.closeAndJoin(); pending.join()
        assertTrue(pending.isCompleted)
        assertFailsWith<IllegalStateException> { reopened.get(keys[2]) }
        store = null
    } finally {
        withContext(NonCancellable) {
            store?.closeAndJoin()
            val cleanup = SecretStore.open(application)
            try { keys.forEach { cleanup.remove(it) } } finally { cleanup.closeAndJoin() }
        }
    }
}
