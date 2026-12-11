@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.capture.apple

import platform.AVFoundation.*

internal actual fun useBorrowedApplicationAudioSession(session:AVCaptureSession) {
    session.usesApplicationAudioSession=true
    session.automaticallyConfiguresApplicationAudioSession=false
}
internal actual fun orientCaptureConnection(connection:AVCaptureConnection) {
    if(connection.isVideoOrientationSupported())connection.videoOrientation=AVCaptureVideoOrientationPortrait
}
