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
    private val session = AVAudioSession.sharedInstance()
    private fun checked(operation: (CPointer<ObjCObjectVar<NSError?>>) -> Boolean) = memScoped {
        val error = alloc<ObjCObjectVar<NSError?>>(); error.value = null
        if (!operation(error.ptr)) throw AudioException(AudioFailure.Backend,error.value?.localizedDescription ?: "Apple audio session operation failed")
    }
    val coordinator = AppleAudioPolicyCoordinator { policy ->
        if (policy == null) checked { session.setActive(false,withOptions=AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation,error=it) }
        else {
            var flags=0uL
            if(policy.mix)flags=flags or AVAudioSessionCategoryOptionMixWithOthers
            if(policy.speaker)flags=flags or AVAudioSessionCategoryOptionDefaultToSpeaker
            if(policy.bluetooth)flags=flags or AVAudioSessionCategoryOptionAllowBluetooth
            checked { session.setCategory(if(policy.recording)AVAudioSessionCategoryPlayAndRecord else AVAudioSessionCategoryPlayback,withOptions=flags,error=it) }
            checked { session.setActive(true,error=it) }
        }
    }
    private val lock=SynchronizedObject()
    private val clients=LinkedHashSet<IosAudioSessionDriver>()
    private val center=NSNotificationCenter.defaultCenter
    private val tokens=mutableListOf<NSObjectProtocol>()
    init {
        tokens+=center.addObserverForName(AVAudioSessionInterruptionNotification,session,null){notification->
            val type=(notification?.userInfo?.get(AVAudioSessionInterruptionTypeKey)as?NSNumber)?.unsignedLongLongValue
            if(type==AVAudioSessionInterruptionTypeBegan)notify(AudioSessionState.Interrupted(false),true)
            else if(type==AVAudioSessionInterruptionTypeEnded){
                val flags=(notification?.userInfo?.get(AVAudioSessionInterruptionOptionKey)as?NSNumber)?.unsignedLongLongValue?:0uL
                notify(AudioSessionState.Interrupted(flags and AVAudioSessionInterruptionOptionShouldResume!=0uL),false)
            }
        }
        tokens+=center.addObserverForName(AVAudioSessionMediaServicesWereResetNotification,session,null){notify(AudioSessionState.Interrupted(false),true)}
        tokens+=center.addObserverForName(AVAudioSessionMediaServicesWereLostNotification,session,null){notify(AudioSessionState.Interrupted(false),true)}
    }
    private fun notify(state:AudioSessionState,retire:Boolean){
        if(retire)coordinator.interrupted()
        val snapshot=synchronized(lock){clients.toList()}
        snapshot.forEach{it.notification(state)}
    }
    fun register(driver:IosAudioSessionDriver){synchronized(lock){clients.add(driver)}}
    fun unregister(driver:IosAudioSessionDriver){synchronized(lock){clients.remove(driver)}}

}
private class IosAudioSessionDriver(private val changed: (AudioSessionState) -> Unit) : AudioSessionDriver {
    private val session = AVAudioSession.sharedInstance()
    override val policyActive:Boolean get()=IosAudioSessions.coordinator.active(this)
    override val capabilities = AudioSessionCapabilities(true, true, true, true)
    private val permission = MutableStateFlow(readPermission())
    override val microphonePermission: StateFlow<AudioMicrophonePermission> = permission.asStateFlow()
    private val closed = atomic(false)
    private val gate=SynchronizedObject()
    private var configuration=AppleAudioRequest(AudioSessionOptions(),false)
    init { IosAudioSessions.register(this) }
    fun notification(state:AudioSessionState){if(!closed.value)changed(state)}
    private fun readPermission(): AudioMicrophonePermission = when (session.recordPermission) {
        AVAudioSessionRecordPermissionGranted -> AudioMicrophonePermission.Granted
        AVAudioSessionRecordPermissionDenied -> AudioMicrophonePermission.Denied
        else -> AudioMicrophonePermission.Unknown
    }
    private fun alive() { if (closed.value) throw closed() }
    override suspend fun configure(options: AudioSessionOptions, input: Boolean) {
        synchronized(gate) {
            alive(); val next=AppleAudioRequest(options,input)
            IosAudioSessions.coordinator.configure(this,next)
            configuration=next
        }
    }
    override suspend fun activate() { synchronized(gate) { alive(); IosAudioSessions.coordinator.activate(this,configuration) } }
    override suspend fun deactivate() { synchronized(gate) { IosAudioSessions.coordinator.remove(this) } }
    override suspend fun requestMicrophonePermission(): AudioMicrophonePermission {
        alive()
        permission.value = readPermission()
        if (permission.value != AudioMicrophonePermission.Unknown) return permission.value
        val description = NSBundle.mainBundle.objectForInfoDictionaryKey("NSMicrophoneUsageDescription") as? String
        if (description.isNullOrBlank()) throw AudioException(AudioFailure.InvalidInput, "Host Info.plist requires NSMicrophoneUsageDescription before microphone access")
        return suspendCancellableCoroutine { continuation ->
            val live=closed;val target=permission
            session.requestRecordPermission { granted ->
                val result = if (granted) AudioMicrophonePermission.Granted else AudioMicrophonePermission.Denied
                if (!live.value) target.value = result
                if(continuation.isActive)continuation.resume(result)
            }
        }
    }
    override suspend fun close() {
        val dispose=synchronized(gate) { closed.compareAndSet(false,true) }
        if(!dispose)return
        IosAudioSessions.unregister(this)
        deactivate()
    }
}
