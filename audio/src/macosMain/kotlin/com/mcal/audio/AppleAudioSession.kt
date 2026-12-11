@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.audio

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.flow.*
import platform.AVFoundation.*
import platform.Foundation.NSBundle
import kotlin.coroutines.resume

internal actual fun platformAudioSessionDriver(changed: (AudioSessionState) -> Unit): AudioSessionDriver = MacAudioSessionDriver()

/** macOS has microphone authorization, but no iOS-style global AVAudioSession categories. */
private class MacAudioSessionDriver : DefaultAudioSessionDriver() {
    override val capabilities = AudioSessionCapabilities(false, false, true, false)
    private val permission = MutableStateFlow(readPermission())
    override val microphonePermission: StateFlow<AudioMicrophonePermission> = permission.asStateFlow()
    private val closed = atomic(false)
    private fun readPermission(): AudioMicrophonePermission = when (AVCaptureDevice.authorizationStatusForMediaType(AVMediaTypeAudio)) {
        AVAuthorizationStatusAuthorized -> AudioMicrophonePermission.Granted
        AVAuthorizationStatusDenied, AVAuthorizationStatusRestricted -> AudioMicrophonePermission.Denied
        else -> AudioMicrophonePermission.Unknown
    }
    override suspend fun requestMicrophonePermission(): AudioMicrophonePermission {
        if (closed.value) throw closed()
        permission.value = readPermission()
        if (permission.value != AudioMicrophonePermission.Unknown) return permission.value
        val description = NSBundle.mainBundle.objectForInfoDictionaryKey("NSMicrophoneUsageDescription") as? String
        if (description.isNullOrBlank()) throw AudioException(AudioFailure.InvalidInput, "Host Info.plist requires NSMicrophoneUsageDescription before microphone access")
        return suspendCancellableCoroutine { continuation ->
            val live=closed;val target=permission
            AVCaptureDevice.requestAccessForMediaType(AVMediaTypeAudio) { granted ->
                val result = if (granted) AudioMicrophonePermission.Granted else AudioMicrophonePermission.Denied
                if (!live.value) target.value = result
                if(continuation.isActive)continuation.resume(result)
            }
        }
    }
    override suspend fun close() { closed.value = true;super.close() }
}
