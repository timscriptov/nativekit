@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.capture.desktop

import com.mcal.capture.*
import com.mcal.capture.engine.NativeCaptureEngine
import kotlinx.cinterop.*
import platform.windows.*

internal actual fun desktopCaptureThreadId(): ULong = GetCurrentThreadId().toULong()
internal actual fun openDesktopCaptureEngine(runtimePath: String?): NativeCaptureEngine {
    for (name in (listOfNotNull(runtimePath) + listOf("nativekit_runtime.dll", "nativekit_capture.dll")).distinct()) {
        val library = LoadLibraryW(name) ?: continue
        try {
            val engine = NativeCaptureEngine { symbol ->
                GetProcAddress(library, symbol)?.reinterpret<ByteVar>()
                    ?: run {
                        val lookup = GetProcAddress(library, "nk_runtime_lookup")?.reinterpret<CFunction<(CPointer<ByteVar>, ULong) -> COpaquePointer?>>()
                        val bytes = symbol.encodeToByteArray()
                        bytes.usePinned { lookup?.invoke(it.addressOf(0), bytes.size.toULong()) }
                    } ?: throw CaptureException(CaptureErrorCode.Configuration, "Missing capture runtime symbol: $symbol")
            }
            engine.requireDesktopProbe()
            return engine
        } catch (_: Exception) { FreeLibrary(library) }
    }
    throw CaptureException(CaptureErrorCode.Unsupported, "Native capture runtime is not packaged")
}
