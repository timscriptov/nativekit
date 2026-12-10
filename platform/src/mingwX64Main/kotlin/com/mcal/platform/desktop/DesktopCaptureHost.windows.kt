@file:OptIn(com.mcal.capture.desktop.DesktopCaptureHostApi::class)
package com.mcal.platform.desktop

import com.mcal.audio.AudioInputLease
import com.mcal.capture.*
import com.mcal.capture.desktop.DesktopCaptureFactory
import kotlinx.coroutines.CoroutineScope

internal actual suspend fun openDesktopCaptureHost(scope: CoroutineScope, runtimePath: String?, changed: (Boolean) -> Unit,
    acquireAudio: suspend () -> AudioInputLease): DesktopCaptureHost = try {
    val capture = DesktopCaptureFactory.create(scope, changed, runtimePath)
    object : DesktopCaptureHost, CaptureFactory by capture {
        override fun setActive(active: Boolean) = capture.setActive(active)
        override fun dispose() = capture.dispose()
        override suspend fun closeAndJoin() = capture.closeAndJoin()
    }
} catch (error: CaptureException) {
    if (error.code == CaptureErrorCode.Unsupported) UnavailableDesktopCapture else throw error
}
