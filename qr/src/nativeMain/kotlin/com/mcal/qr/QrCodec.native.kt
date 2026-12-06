@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.qr

import kotlinx.cinterop.toKString
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import platform.posix.getenv

internal actual suspend fun platformQrCodec(): QrCodec {
    currentCoroutineContext().ensureActive()
    val codec = NativeQrCodec.open(getenv("NATIVEKIT_RUNTIME_LIBRARY")?.toKString())
    try {
        currentCoroutineContext().ensureActive()
        return codec
    } catch (error: Throwable) {
        try { codec.close() } catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
        throw error
    }
}
