@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.capture.desktop

import com.mcal.capture.*
import com.mcal.capture.engine.NativeCaptureEngine
import kotlinx.cinterop.*
import platform.posix.*

internal actual fun desktopCaptureThreadId(): ULong = pthread_self().toULong()
internal actual fun openDesktopCaptureEngine(runtimePath: String?): NativeCaptureEngine {
    for (name in (listOfNotNull(runtimePath) + listOf("libnativekit_runtime.so", "libnativekit_capture.so")).distinct()) {
        val library = dlopen(name, RTLD_NOW or RTLD_LOCAL) ?: continue
        try {
            val engine = NativeCaptureEngine { symbol ->
                dlsym(library, symbol) ?: run {
                    val lookup = dlsym(library, "nk_runtime_lookup")?.reinterpret<CFunction<(CPointer<ByteVar>, ULong) -> COpaquePointer?>>()
                    val bytes = symbol.encodeToByteArray()
                    bytes.usePinned { lookup?.invoke(it.addressOf(0), bytes.size.toULong()) }
                } ?: throw CaptureException(CaptureErrorCode.Configuration, "Missing capture runtime symbol: $symbol")
            }
            engine.requireDesktopProbe()
            return engine
        } catch (_: Exception) { dlclose(library) }
    }
    throw CaptureException(CaptureErrorCode.Unsupported, "Native capture runtime is not packaged")
}
