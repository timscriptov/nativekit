@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.capture.apple

import com.mcal.capture.*
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.AVFoundation.*
import platform.Foundation.NSBundle
import kotlin.coroutines.resume

internal fun requireCapturePermission(media:String?,description:String) {
    val type=media ?: throw CaptureException(CaptureErrorCode.Unsupported,"Capture media type unavailable")
    val usage=NSBundle.mainBundle.objectForInfoDictionaryKey(description) as? String
    if(usage.isNullOrBlank())throw CaptureException(CaptureErrorCode.Configuration,"Host Info.plist requires $description")
    when(AVCaptureDevice.authorizationStatusForMediaType(type)) {
        AVAuthorizationStatusAuthorized->return
        AVAuthorizationStatusRestricted->throw CaptureException(CaptureErrorCode.PermissionBlocked,"Capture permission is restricted by the system")
        else->throw CaptureException(CaptureErrorCode.PermissionDenied,"Capture permission must be granted before opening a device")
    }
}
internal suspend fun capturePermission(media:String?,description:String) {
    val type=media ?: throw CaptureException(CaptureErrorCode.Unsupported,"Capture media type unavailable")
    val usage=NSBundle.mainBundle.objectForInfoDictionaryKey(description) as? String
    if(usage.isNullOrBlank())throw CaptureException(CaptureErrorCode.Configuration,"Host Info.plist requires $description")
    when(AVCaptureDevice.authorizationStatusForMediaType(type)) {
        AVAuthorizationStatusAuthorized->return
        AVAuthorizationStatusRestricted->throw CaptureException(CaptureErrorCode.PermissionBlocked,"Capture permission is restricted by the system")
        AVAuthorizationStatusDenied->throw CaptureException(CaptureErrorCode.PermissionDenied,"Capture permission was denied")
    }
    val granted=suspendCancellableCoroutine<Boolean> { pending ->
        AVCaptureDevice.requestAccessForMediaType(type) { allowed -> if(pending.isActive)pending.resume(allowed) }
    }
    if(!granted)throw CaptureException(CaptureErrorCode.PermissionDenied,"Capture permission was denied")
}
internal expect fun useBorrowedApplicationAudioSession(session:AVCaptureSession)
internal expect fun orientCaptureConnection(connection:AVCaptureConnection)
