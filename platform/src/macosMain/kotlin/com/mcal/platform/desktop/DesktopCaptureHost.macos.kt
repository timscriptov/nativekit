@file:OptIn(com.mcal.capture.apple.AppleCaptureHostApi::class)
package com.mcal.platform.desktop

import com.mcal.audio.AudioInputLease
import com.mcal.capture.CaptureFactory
import com.mcal.capture.apple.AppleCaptureFactory
import com.mcal.platform.apple.appleCaptureAudioLease
import kotlinx.coroutines.CoroutineScope

internal actual suspend fun openDesktopCaptureHost(scope: CoroutineScope, runtimePath: String?, changed: (Boolean) -> Unit,
    acquireAudio: suspend () -> AudioInputLease): DesktopCaptureHost {
    val capture = AppleCaptureFactory(scope, { appleCaptureAudioLease(acquireAudio()) }, changed)
    return object : DesktopCaptureHost, CaptureFactory by capture {
        override fun setActive(active: Boolean) = capture.setActive(active)
        override fun dispose() = capture.dispose()
        override suspend fun closeAndJoin() = capture.closeAndJoin()
    }
}
