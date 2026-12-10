package com.mcal.capture.desktop

import com.mcal.capture.engine.NativeCaptureEngine
import com.mcal.capture.CaptureErrorCode
import com.mcal.capture.CaptureException
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

internal expect fun openDesktopCaptureEngine(runtimePath: String?): NativeCaptureEngine
internal expect fun desktopCaptureThreadId(): ULong
internal object DesktopCaptureEngine {
    private val lock = SynchronizedObject()
    // Engine code is process-pinned for late native callbacks; never alias distinct paths.
    private val instances = linkedMapOf<String?, NativeCaptureEngine>()
    fun instance(path: String?): NativeCaptureEngine = synchronized(lock) {
        require(path == null || path.isNotBlank() && path.length <= 32768)
        instances[path]?.let { return@synchronized it }
        if (instances.size >= 4) throw CaptureException(CaptureErrorCode.Configuration, "Too many capture runtime paths")
        openDesktopCaptureEngine(path).also { instances[path] = it }
    }
}
