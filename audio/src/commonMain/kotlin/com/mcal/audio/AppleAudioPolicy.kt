package com.mcal.audio

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/** Pure SDK policy, independent of AVAudioSession, so process-wide overlap is testable. */
internal data class AppleAudioRequest(val options: AudioSessionOptions, val input: Boolean)
internal data class AppleAudioPolicy(val recording: Boolean, val mix: Boolean, val speaker: Boolean, val bluetooth: Boolean)
internal fun aggregateAppleAudioPolicy(requests: Collection<AppleAudioRequest>): AppleAudioPolicy? {
    if (requests.isEmpty()) return null
    val recording = requests.any { it.input || it.options.category == AudioSessionCategory.PlayAndRecord }
    if (recording && requests.any { it.options.category == AudioSessionCategory.Playback })
        throw AudioException(AudioFailure.DeviceBusy, "An explicit playback owner cannot share a recording audio session")
    val first = requests.first().options
    if (requests.any { it.options.mixWithOthers != first.mixWithOthers || it.options.defaultToSpeaker != first.defaultToSpeaker || it.options.allowBluetooth != first.allowBluetooth })
        throw AudioException(AudioFailure.DeviceBusy, "Active Apple audio owners requested conflicting route options")
    if (!recording && (first.defaultToSpeaker || first.allowBluetooth))
        throw AudioException(AudioFailure.Unsupported, "Speaker and Bluetooth input options require a recording session category")
    return AppleAudioPolicy(recording,first.mixWithOthers,first.defaultToSpeaker,first.allowBluetooth)
}

/** Active owners only. Inactive configuration is local and never changes another owner's OS policy. */
internal class AppleAudioPolicyCoordinator(private val apply: (AppleAudioPolicy?) -> Unit) {
    private val lock = SynchronizedObject()
    private val owners = LinkedHashMap<Any, AppleAudioRequest>()
    private var applied: AppleAudioPolicy? = null
    private var healthy=true
    fun active(owner:Any):Boolean=synchronized(lock){owner in owners&&healthy}
    internal val activeOwners: Int get() = synchronized(lock) { owners.size }
    internal val policy: AppleAudioPolicy? get() = synchronized(lock) { applied }
    fun configure(owner: Any, request: AppleAudioRequest) = synchronized(lock) {
        if (owner in owners) update(owner,request)
        else aggregateAppleAudioPolicy(listOf(request))
    }
    fun activate(owner: Any, request: AppleAudioRequest) = synchronized(lock) { update(owner,request) }
    private fun update(owner: Any, request: AppleAudioRequest) {
        val next = LinkedHashMap(owners).apply { put(owner,request) }
        val policy = aggregateAppleAudioPolicy(next.values)
        if (policy != applied || !healthy) {
            try { apply(policy) } catch (failure: Throwable) {
                try { apply(applied);healthy=true } catch (rollback: Throwable) { healthy=false;if (failure !== rollback) failure.addSuppressed(rollback) }
                throw failure
            }
        }
        owners.clear(); owners.putAll(next); applied = policy;healthy=true
    }
    /** Terminal removal never retains a disposed owner, including a failed OS deactivation. */
    fun remove(owner: Any) = synchronized(lock) {
        if (owner !in owners) return@synchronized
        val next = LinkedHashMap(owners).apply { remove(owner) }
        val policy = aggregateAppleAudioPolicy(next.values)
        try { if (policy != applied || !healthy) apply(policy);healthy=true }
        catch(failure:Throwable){healthy=false;throw failure}
        finally { owners.clear(); owners.putAll(next); applied = policy }
    }
    /** An OS interruption invalidates activation; it must not reactivate other owners from a callback. */
    fun interrupted() = synchronized(lock) { owners.clear(); applied = null;healthy=true }
}
