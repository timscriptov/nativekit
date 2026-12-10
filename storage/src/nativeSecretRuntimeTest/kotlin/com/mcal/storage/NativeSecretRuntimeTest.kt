@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.mcal.storage

import kotlinx.cinterop.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import platform.posix.*
import kotlin.test.*

/** Real Secret Service only; its database and D-Bus session must be isolated by the caller. */
class NativeSecretRuntimeTest {
    private fun assertExpectedRuntimeMapped() = memScoped {
        val expected = getenv("NATIVEKIT_SECRET_TEST_RUNTIME")?.toKString()
            ?: error("Missing verified runtime path")
        val file = fopen("/proc/self/maps", "r") ?: error("Cannot inspect loaded runtime")
        val buffer = allocArray<ByteVar>(8192)
        val paths = mutableSetOf<String>()
        try {
            while (fgets(buffer, 8192, file) != null) {
                val line = buffer.toKString()
                if (line.contains("libnativekit_runtime.so")) {
                    val start = line.indexOf('/')
                    check(start >= 0) { "Runtime map has no absolute path" }
                    paths += line.substring(start).trim()
                }
            }
        } finally { fclose(file) }
        assertEquals(setOf(expected), paths, "A different runtime was mapped")
    }

    @Test fun publicVaultRoundTripAndOwnedClose() = runTest {
        exerciseSecretStore(SecretBackend.LinuxSecretService, ::assertExpectedRuntimeMapped)
    }
}
