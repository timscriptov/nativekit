@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.capture.android

import com.mcal.capture.*
import com.mcal.capture.engine.NativeCaptureEngine
import kotlinx.cinterop.*
import platform.posix.*

/** Android keeps its process-owned packaged library and existing ABI behavior. */
internal val NativeCaptureEngine.Companion.instance: NativeCaptureEngine get() = AndroidCaptureEngine.instance
private object AndroidCaptureEngine {
    val instance: NativeCaptureEngine by lazy {
        val library = dlopen("libnativekit_capture.so", RTLD_NOW or RTLD_LOCAL)
            ?: throw CaptureException(CaptureErrorCode.Configuration, "Native capture engine is not packaged")
        try { NativeCaptureEngine { name -> dlsym(library, name)
            ?: throw CaptureException(CaptureErrorCode.Configuration, "Missing native capture ABI method: $name") }
        } catch (error: Throwable) { dlclose(library); throw error }
    }
}
