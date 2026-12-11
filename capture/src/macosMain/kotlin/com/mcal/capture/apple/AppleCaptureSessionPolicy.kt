@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.capture.apple

import platform.AVFoundation.*

internal actual fun useBorrowedApplicationAudioSession(session:AVCaptureSession) {}
internal actual fun orientCaptureConnection(connection:AVCaptureConnection) {}
