@file:OptIn(com.mcal.audio.AudioHostApi::class, com.mcal.capture.apple.AppleCaptureHostApi::class)
package com.mcal.platform.apple

import com.mcal.audio.AudioInputLease
import com.mcal.capture.apple.AppleCaptureAudioLease
import kotlinx.coroutines.flow.StateFlow

internal fun appleCaptureAudioLease(lease: AudioInputLease): AppleCaptureAudioLease = object : AppleCaptureAudioLease {
    override val active: StateFlow<Boolean> get() = lease.active
    override fun installInputShutdown(stopInput: suspend () -> Unit): AutoCloseable = lease.installInputShutdown(stopInput)
    override suspend fun closeAndJoin() = lease.closeAndJoin()
}
