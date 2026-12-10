package com.mcal.platform.desktop

import com.mcal.audio.AudioInputLease
import com.mcal.capture.*
import kotlinx.coroutines.CoroutineScope

/** Host-only lifetime around the selected SDK capture backend. */
internal interface DesktopCaptureHost : CaptureFactory {
    fun setActive(active: Boolean)
    fun dispose()
    suspend fun closeAndJoin()
}
internal expect suspend fun openDesktopCaptureHost(scope: CoroutineScope, runtimePath: String?, changed: (Boolean) -> Unit,
    acquireAudio: suspend () -> AudioInputLease): DesktopCaptureHost

internal object UnavailableDesktopCapture : DesktopCaptureHost {
    override val captureCapabilities = CaptureCapabilities()
    override fun setActive(active: Boolean) {}
    override fun dispose() {}
    override suspend fun closeAndJoin() {}
    override suspend fun prepareCapture(camera: Boolean, audio: Boolean, rearCamera: Boolean) {
        if (camera || audio) unavailable()
    }
    override fun camera(rear: Boolean): CameraPreview = unavailable()
    override fun record(output: CaptureOutput, request: CaptureRequest): CaptureRecording = unavailable()
    override suspend fun jpeg(frame: VideoFrame): ByteArray = unavailable()
    private fun unavailable(): Nothing = throw CaptureException(CaptureErrorCode.Unsupported, "Capture backend is unavailable")
}
