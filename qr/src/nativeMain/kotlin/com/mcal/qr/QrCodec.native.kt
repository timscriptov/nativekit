@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.qr

import kotlinx.cinterop.toKString
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import platform.posix.getenv

internal actual suspend fun platformQrCodec(): QrCodec = cancelSafeOpen {
    NativeQrCodec.open(getenv("NATIVEKIT_RUNTIME_LIBRARY")?.toKString())
}

internal actual suspend fun platformQrRuntime(): QrRuntime = cancelSafeOpen {
    NativeQrRuntime.open(getenv("NATIVEKIT_RUNTIME_LIBRARY")?.toKString())
}

private suspend fun <T : AutoCloseable> cancelSafeOpen(open: () -> T): T {
    currentCoroutineContext().ensureActive()
    val codec = open()
    try {
        currentCoroutineContext().ensureActive()
        return codec
    } catch (error: Throwable) {
        try { codec.close() } catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
        throw error
    }
}
