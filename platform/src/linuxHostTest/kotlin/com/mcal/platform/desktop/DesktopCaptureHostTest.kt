package com.mcal.platform.desktop

import com.mcal.capture.CaptureErrorCode
import com.mcal.capture.CaptureException
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class DesktopCaptureHostTest {
    @Test fun missingBackendReportsUnsupportedInsteadOfPretendingCaptureWorks() {
        assertFalse(UnavailableDesktopCapture.captureCapabilities.photo)
        assertFalse(UnavailableDesktopCapture.captureCapabilities.audio)
        assertEquals(CaptureErrorCode.Unsupported,
            assertFailsWith<CaptureException> { UnavailableDesktopCapture.camera(false) }.code)
    }
    @Test fun missingBackendRejectsPreparation() = runBlocking {
        assertEquals(CaptureErrorCode.Unsupported,
            assertFailsWith<CaptureException> { UnavailableDesktopCapture.prepareCapture(camera = true, audio = false, rearCamera = true) }.code)
    }
}
