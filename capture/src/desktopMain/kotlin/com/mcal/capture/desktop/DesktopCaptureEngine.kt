package com.mcal.capture.desktop

import com.mcal.capture.engine.NativeCaptureEngine

internal expect fun openDesktopCaptureEngine(): NativeCaptureEngine
internal expect fun desktopCaptureThreadId(): ULong
internal object DesktopCaptureEngine { val instance: NativeCaptureEngine by lazy { openDesktopCaptureEngine() } }
