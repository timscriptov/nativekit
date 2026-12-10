package com.mcal.audio

import kotlin.test.*

class AppleAudioPolicyTest {
    private fun request(category:AudioSessionCategory=AudioSessionCategory.Automatic,input:Boolean=false,mix:Boolean=false,speaker:Boolean=false)=
        AppleAudioRequest(AudioSessionOptions(category,mix,speaker,false),input)
    @Test fun automaticPlaybackOwnersPromoteAndRestoreWithTheLastInputOwner(){
        val applied=ArrayList<AppleAudioPolicy?>();val policy=AppleAudioPolicyCoordinator{applied+=it};val playback=Any();val first=Any();val second=Any()
        policy.activate(playback,request());assertFalse(policy.policy!!.recording)
        policy.activate(first,request(input=true));policy.activate(second,request(input=true));assertTrue(policy.policy!!.recording);assertEquals(3,policy.activeOwners)
        policy.remove(first);assertTrue(policy.policy!!.recording)
        policy.remove(second);assertFalse(policy.policy!!.recording);assertEquals(1,policy.activeOwners)
        policy.remove(playback);assertNull(policy.policy);assertEquals(0,policy.activeOwners)
        assertEquals(listOf(false,true,false,null),applied.map{it?.recording})
    }
    @Test fun inactiveConfigureNeverChangesAnotherOwnersCategoryOrActivation(){
        var calls=0;val policy=AppleAudioPolicyCoordinator{calls++};val active=Any();val inactive=Any()
        policy.activate(active,request());val before=policy.policy
        policy.configure(inactive,request(AudioSessionCategory.PlayAndRecord,true,speaker=true))
        assertEquals(before,policy.policy);assertEquals(1,calls);assertEquals(1,policy.activeOwners)
    }
    @Test fun explicitPlaybackAndRouteConflictsLeavePriorPolicyUntouched(){
        val policy=AppleAudioPolicyCoordinator{};val playback=Any();policy.activate(playback,request(AudioSessionCategory.Playback));val before=policy.policy
        assertEquals(AudioFailure.DeviceBusy,assertFailsWith<AudioException>{policy.activate(Any(),request(input=true))}.kind)
        assertEquals(before,policy.policy);assertEquals(1,policy.activeOwners)
        policy.remove(playback);val automatic=Any();policy.activate(automatic,request())
        assertEquals(AudioFailure.DeviceBusy,assertFailsWith<AudioException>{policy.activate(Any(),request(input=true,mix=true))}.kind)
        assertFalse(policy.policy!!.recording);assertEquals(1,policy.activeOwners)
    }
    @Test fun failedOsApplyRollsBackAndDoesNotAdmitAPhantomOwner(){
        var os:AppleAudioPolicy?=null;var fail=true
        val policy=AppleAudioPolicyCoordinator{next->os=next;if(next?.recording==true&&fail){fail=false;throw AudioException(AudioFailure.Backend,"activation failed")}}
        val first=Any();policy.activate(first,request());val old=policy.policy
        assertFailsWith<AudioException>{policy.activate(Any(),request(input=true))}
        assertEquals(old,os);assertEquals(old,policy.policy);assertEquals(1,policy.activeOwners)
    }
    @Test fun interruptionAndFailedRemovalDoNotRetainDisposedOwners(){
        var reject=false;val policy=AppleAudioPolicyCoordinator{if(reject)throw AudioException(AudioFailure.Backend,"deactivation failed")};val owner=Any()
        policy.activate(owner,request(input=true));reject=true;assertFailsWith<AudioException>{policy.remove(owner)};assertEquals(0,policy.activeOwners)
        reject=false;policy.activate(Any(),request());policy.interrupted();assertEquals(0,policy.activeOwners);assertNull(policy.policy)
    }
}
