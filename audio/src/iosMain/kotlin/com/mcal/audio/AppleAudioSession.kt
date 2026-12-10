@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.audio

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.cinterop.*
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.flow.*
import platform.AVFAudio.*
import platform.Foundation.*
import platform.darwin.NSObjectProtocol
import kotlin.coroutines.resume

internal actual fun platformAudioSessionDriver(changed: (AudioSessionState) -> Unit): AudioSessionDriver = IosAudioSessionDriver(changed)

/** AVAudioSession is process-wide. Compatible SDK runtimes share activation;
 * a runtime cannot silently replace another live runtime's category/route policy.
 */
private object IosAudioSessions {
    val lock = SynchronizedObject()
    val active = mutableMapOf<IosAudioSessionDriver, Pair<String?, ULong>>()
}
private class IosAudioSessionDriver(private val changed: (AudioSessionState) -> Unit) : AudioSessionDriver {
    private val session = AVAudioSession.sharedInstance()
    override val capabilities = AudioSessionCapabilities(true, true, true, true)
    private val permission = MutableStateFlow(readPermission())
    override val microphonePermission: StateFlow<AudioMicrophonePermission> = permission.asStateFlow()
    private val closed = atomic(false)
    private var configuration: Pair<String?, ULong> = AVAudioSessionCategoryPlayback to 0uL
    private val center = NSNotificationCenter.defaultCenter
    private val tokens = mutableListOf<NSObjectProtocol>()
    init {
        tokens += center.addObserverForName(AVAudioSessionInterruptionNotification, session, null) { notification ->
            if (!closed.value) {
                val type = (notification?.userInfo?.get(AVAudioSessionInterruptionTypeKey) as? NSNumber)?.unsignedLongLongValue
                if (type == AVAudioSessionInterruptionTypeBegan) {
                    synchronized(IosAudioSessions.lock) { IosAudioSessions.active.remove(this) }
                    changed(AudioSessionState.Interrupted(false))
                } else if (type == AVAudioSessionInterruptionTypeEnded) {
                    val flags = (notification?.userInfo?.get(AVAudioSessionInterruptionOptionKey) as? NSNumber)?.unsignedLongLongValue ?: 0uL
                    changed(AudioSessionState.Interrupted(flags and AVAudioSessionInterruptionOptionShouldResume != 0uL))
                }
            }
        }
        tokens += center.addObserverForName(AVAudioSessionMediaServicesWereResetNotification, session, null) {
            if (!closed.value) {
                synchronized(IosAudioSessions.lock) { IosAudioSessions.active.remove(this) }
                changed(AudioSessionState.Interrupted(false))
            }
        }
        tokens += center.addObserverForName(AVAudioSessionMediaServicesWereLostNotification, session, null) {
            if (!closed.value) {
                synchronized(IosAudioSessions.lock) { IosAudioSessions.active.remove(this) }
                changed(AudioSessionState.Interrupted(false))
            }
        }
    }
    private fun readPermission(): AudioMicrophonePermission = when (session.recordPermission) {
        AVAudioSessionRecordPermissionGranted -> AudioMicrophonePermission.Granted
        AVAudioSessionRecordPermissionDenied -> AudioMicrophonePermission.Denied
        else -> AudioMicrophonePermission.Unknown
    }
    private fun alive() { if (closed.value) throw closed() }
    private fun checked(operation: (CPointer<ObjCObjectVar<NSError?>>) -> Boolean) = memScoped {
        val error = alloc<ObjCObjectVar<NSError?>>()
        error.value = null
        if (!operation(error.ptr)) throw AudioException(AudioFailure.Backend, error.value?.localizedDescription ?: "Apple audio session operation failed")
    }
    override suspend fun configure(options: AudioSessionOptions, input: Boolean) {
        alive()
        val recording = options.category == AudioSessionCategory.PlayAndRecord || options.category == AudioSessionCategory.Automatic && input
        if (!recording && (options.defaultToSpeaker || options.allowBluetooth))
            throw AudioException(AudioFailure.Unsupported, "Speaker and Bluetooth input options require a recording session category")
        var flags = 0uL
        if (options.mixWithOthers) flags = flags or AVAudioSessionCategoryOptionMixWithOthers
        if (options.defaultToSpeaker) flags = flags or AVAudioSessionCategoryOptionDefaultToSpeaker
        if (options.allowBluetooth) flags = flags or AVAudioSessionCategoryOptionAllowBluetooth
        val next = (if (recording) AVAudioSessionCategoryPlayAndRecord else AVAudioSessionCategoryPlayback) to flags
        synchronized(IosAudioSessions.lock) {
            if (IosAudioSessions.active.any { it.key !== this && it.value != next })
                throw AudioException(AudioFailure.DeviceBusy, "Another SDK runtime owns a different Apple audio session policy")
            checked { session.setCategory(next.first, withOptions = next.second, error = it) }
            configuration = next
            if (IosAudioSessions.active.containsKey(this)) IosAudioSessions.active[this] = next
        }
    }
    override suspend fun activate() {
        alive()
        synchronized(IosAudioSessions.lock) {
            if (IosAudioSessions.active.any { it.key !== this && it.value != configuration })
                throw AudioException(AudioFailure.DeviceBusy, "Another SDK runtime owns a different Apple audio session policy")
            checked { session.setActive(true, error = it) }
            IosAudioSessions.active[this] = configuration
        }
    }
    override suspend fun deactivate() {
        synchronized(IosAudioSessions.lock) {
            val owned = IosAudioSessions.active.remove(this) != null
            if (owned && IosAudioSessions.active.isEmpty()) checked {
                session.setActive(false, withOptions = AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation, error = it)
            }
        }
    }
    override suspend fun requestMicrophonePermission(): AudioMicrophonePermission {
        alive()
        permission.value = readPermission()
        if (permission.value != AudioMicrophonePermission.Unknown) return permission.value
        val description = NSBundle.mainBundle.objectForInfoDictionaryKey("NSMicrophoneUsageDescription") as? String
        if (description.isNullOrBlank()) throw AudioException(AudioFailure.InvalidInput, "Host Info.plist requires NSMicrophoneUsageDescription before microphone access")
        return suspendCancellableCoroutine { continuation ->
            session.requestRecordPermission { granted ->
                val result = if (granted) AudioMicrophonePermission.Granted else AudioMicrophonePermission.Denied
                if (!closed.value) permission.value = result
                continuation.resume(result)
            }
        }
    }
    override suspend fun close() {
        if (!closed.compareAndSet(false, true)) return
        try { deactivate() } finally { for (token in tokens) center.removeObserver(token); tokens.clear() }
    }
}
