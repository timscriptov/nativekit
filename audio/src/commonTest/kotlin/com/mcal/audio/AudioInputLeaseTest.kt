@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class,AudioHostApi::class)
package com.mcal.audio

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlin.test.*

internal class LeaseDriver:DefaultAudioSessionDriver(){
    override val capabilities=AudioSessionCapabilities(true,true,true,true)
    private val permission=MutableStateFlow(AudioMicrophonePermission.Unknown)
    override val microphonePermission=permission.asStateFlow()
    var permissionGate:CompletableDeferred<Unit>?=null
    var activationGate:CompletableDeferred<Unit>?=null
    var denied=false;var activationFailure=false;var closed=false;var requests=0;var activated=false;var deactivations=0
    override val policyActive:Boolean get()=activated
    val inputPolicy=ArrayList<Boolean>()
    override suspend fun configure(options:AudioSessionOptions,input:Boolean){inputPolicy+=input}
    override suspend fun activate(){activationGate?.await();if(activationFailure)throw AudioException(AudioFailure.Interrupted,"focus denied");activated=true}
    override suspend fun deactivate(){deactivations++;activated=false}
    override suspend fun requestMicrophonePermission():AudioMicrophonePermission{requests++;permissionGate?.await();permission.value=if(denied)AudioMicrophonePermission.Denied else AudioMicrophonePermission.Granted;return permission.value}
    override suspend fun close(){closed=true;activated=false}
}
class AudioInputLeaseTest {
    @Test fun overlappingLeasesHoldInputUntilTheLastClosesWithoutPcm()=runTest{
        val parent=CoroutineScope(StandardTestDispatcher(testScheduler)+SupervisorJob());val driver=LeaseDriver();val session=SdkAudioSession(parent,{}){driver}
        val first=session.acquireInputLease();val second=session.acquireInputLease();assertTrue(first.active.value);assertTrue(second.active.value);assertEquals(2,session.retainedInputLeases)
        session.configure(AudioSessionOptions());session.activate();assertTrue(first.active.value)
        assertEquals(AudioFailure.DeviceBusy,assertFailsWith<AudioException>{session.configure(AudioSessionOptions(AudioSessionCategory.Playback))}.kind)
        assertTrue(second.active.value);first.closeAndJoin();assertFalse(first.active.value);assertTrue(driver.inputPolicy.last());second.closeAndJoin();assertFalse(second.active.value);assertFalse(driver.inputPolicy.last());assertEquals(0,session.retainedInputLeases)
        session.closeAndJoin();parent.cancel();parent.coroutineContext[Job]!!.join()
    }
    @Test fun inputStreamHoldsItsPolicyTokenUntilActualStreamClose()=runTest{
        val parent=CoroutineScope(StandardTestDispatcher(testScheduler)+SupervisorJob());val driver=LeaseDriver();val session=SdkAudioSession(parent,{}){driver};var pcmPolicy:AudioInputLease?=null
        session.openStream(true){pcmPolicy=it};val other=session.acquireInputLease();other.closeAndJoin();assertTrue(driver.inputPolicy.last());assertTrue(pcmPolicy!!.active.value)
        pcmPolicy!!.closeAndJoin();assertFalse(driver.inputPolicy.last());session.closeAndJoin();parent.cancel();parent.coroutineContext[Job]!!.join()
    }
    @Test fun deactivationCancelsAndJoinsPendingPermissionWithoutBlockingPlayback()=runTest{
        val parent=CoroutineScope(StandardTestDispatcher(testScheduler)+SupervisorJob());val driver=LeaseDriver().also{it.permissionGate=CompletableDeferred()};val session=SdkAudioSession(parent,{}){driver}
        val pending=async{session.acquireInputLease()};runCurrent();assertEquals(1,session.pendingInputLeases);session.open(false){}
        session.deactivate();assertFailsWith<CancellationException>{pending.await()};assertEquals(0,session.pendingInputLeases);assertEquals(0,session.retainedInputLeases);assertEquals(AudioSessionState.Inactive,session.state.value)
        driver.permissionGate!!.complete(Unit);runCurrent();assertFalse(driver.activated);session.closeAndJoin();parent.cancel();parent.coroutineContext[Job]!!.join()
    }
    @Test fun interruptionImmediatelyRetiresActiveLeasesAndJoinsPendingFocus()=runTest{
        val parent=CoroutineScope(StandardTestDispatcher(testScheduler)+SupervisorJob());val driver=LeaseDriver();lateinit var notify:(AudioSessionState)->Unit;val session=SdkAudioSession(parent,{}){notify=it;driver}
        val lease=session.acquireInputLease();driver.activationGate=CompletableDeferred();val pending=async{session.acquireInputLease()};runCurrent()
        notify(AudioSessionState.Interrupted(false));assertFalse(lease.active.value);runCurrent();assertFailsWith<CancellationException>{pending.await()};assertEquals(0,session.retainedInputLeases)
        driver.activationGate!!.complete(Unit);runCurrent();session.closeAndJoin();parent.cancel();parent.coroutineContext[Job]!!.join()
    }
    @Test fun deniedPermissionAndFailedActivationAdmitNoLease()=runTest{
        val parent=CoroutineScope(StandardTestDispatcher(testScheduler)+SupervisorJob());val driver=LeaseDriver().also{it.denied=true};val session=SdkAudioSession(parent,{}){driver}
        repeat(128){assertEquals(AudioFailure.PermissionDenied,assertFailsWith<AudioException>{session.acquireInputLease()}.kind)}
        assertEquals(0,session.pendingInputLeases);assertEquals(0,session.retainedInputLeases);assertFalse(driver.activated)
        driver.denied=false;driver.activationFailure=true;assertFailsWith<AudioException>{session.acquireInputLease()};assertFalse(driver.activated);assertEquals(AudioSessionState.Inactive,session.state.value);assertEquals(0,session.retainedInputLeases)
        session.closeAndJoin();parent.cancel();parent.coroutineContext[Job]!!.join()
    }
    @Test fun leasesAreBoundedAndClosingReleasesTheBudget()=runTest{
        val parent=CoroutineScope(StandardTestDispatcher(testScheduler)+SupervisorJob());val session=SdkAudioSession(parent,{}){LeaseDriver()};val leases=List(64){session.acquireInputLease()}
        assertEquals(AudioFailure.Limit,assertFailsWith<AudioException>{session.acquireInputLease()}.kind);leases.forEach{it.closeAndJoin()};assertEquals(0,session.retainedInputLeases)
        repeat(128){session.acquireInputLease().closeAndJoin()};assertEquals(0,session.retainedInputLeases);session.closeAndJoin();parent.cancel();parent.coroutineContext[Job]!!.join()
    }
    @Test fun parentCancellationClosesSessionAndItsInputOwnership()=runTest{
        val parent=CoroutineScope(StandardTestDispatcher(testScheduler)+SupervisorJob());val driver=LeaseDriver();val session=SdkAudioSession(parent,{}){driver};val lease=session.acquireInputLease()
        parent.cancel();parent.coroutineContext[Job]!!.join();assertFalse(lease.active.value);assertEquals(AudioSessionState.Closed,session.state.value);assertTrue(driver.closed);lease.closeAndJoin()
    }
    @Test fun categoryLessSdkDriversExposeAnOwnershipLeaseWithoutFakeRoutes()=runTest{
        val parent=CoroutineScope(StandardTestDispatcher(testScheduler)+SupervisorJob());val session=SdkAudioSession(parent,{}){DefaultAudioSessionDriver()};assertFalse(session.capabilities.categories);assertFalse(session.capabilities.routeOptions)
        val lease=session.acquireInputLease();assertTrue(lease.active.value);assertEquals(AudioFailure.Unsupported,assertFailsWith<AudioException>{session.configure(AudioSessionOptions(mixWithOthers=true))}.kind);assertTrue(lease.active.value)
        session.closeAndJoin();assertFalse(lease.active.value);parent.cancel();parent.coroutineContext[Job]!!.join()
    }
    @Test fun sdkRevocationJoinsDeviceShutdownBeforePolicyDeactivation()=runTest{
        val parent=CoroutineScope(StandardTestDispatcher(testScheduler)+SupervisorJob());val driver=LeaseDriver();val events=ArrayList<String>();val session=SdkAudioSession(parent,{events+="pcm"}){driver}
        val lease=session.acquireInputLease();val entered=CompletableDeferred<Unit>();val permit=CompletableDeferred<Unit>();var calls=0
        val registration=lease.installInputShutdown{calls++;events+="stop-start";entered.complete(Unit);permit.await();events+="stop-end"}
        val closing=async{session.deactivate()};runCurrent();entered.await();assertFalse(lease.active.value);assertTrue(driver.activated);assertEquals(0,driver.deactivations);assertFalse(closing.isCompleted)
        registration.close();val leaseClosing=async{lease.closeAndJoin()};runCurrent();assertFalse(leaseClosing.isCompleted)
        permit.complete(Unit);closing.await();leaseClosing.await();assertFalse(driver.activated);assertEquals(1,calls);assertTrue(events.indexOf("stop-end")>events.indexOf("stop-start"))
        assertEquals(AudioFailure.Closed,assertFailsWith<AudioException>{lease.installInputShutdown{}}.kind)
        session.closeAndJoin();parent.cancel();parent.coroutineContext[Job]!!.join()
    }
    @Test fun shutdownCallbackRejectsOwnLeaseAndSessionReentryWithoutHoldingAGate()=runTest{
        val parent=CoroutineScope(StandardTestDispatcher(testScheduler)+SupervisorJob());val session=SdkAudioSession(parent,{}){LeaseDriver()};val lease=session.acquireInputLease();var stopped=false
        lease.installInputShutdown{
            assertEquals(AudioFailure.InvalidInput,assertFailsWith<AudioException>{lease.closeAndJoin()}.kind)
            assertEquals(AudioFailure.InvalidInput,assertFailsWith<AudioException>{session.deactivate()}.kind)
            assertEquals(AudioFailure.InvalidInput,assertFailsWith<AudioException>{session.acquireInputLease()}.kind)
            stopped=true
        }
        session.deactivate();assertTrue(stopped);assertFalse(lease.active.value);session.closeAndJoin();parent.cancel();parent.coroutineContext[Job]!!.join()
    }
    @Test fun shutdownFailureStillJoinsOtherCallbacksAndAttemptsDriverCleanup()=runTest{
        val parent=CoroutineScope(StandardTestDispatcher(testScheduler)+SupervisorJob());val driver=LeaseDriver();val session=SdkAudioSession(parent,{}){driver};val first=session.acquireInputLease();val second=session.acquireInputLease();var stopped=false
        first.installInputShutdown{throw AudioException(AudioFailure.Backend,"stop failed")};second.installInputShutdown{stopped=true}
        assertFailsWith<AudioException>{session.deactivate()};assertTrue(stopped);assertFalse(first.active.value);assertFalse(second.active.value);assertFalse(driver.activated);assertTrue(driver.deactivations>0);assertEquals(0,session.retainedInputLeases)
        session.closeAndJoin();parent.cancel();parent.coroutineContext[Job]!!.join()
    }
    @Test fun registrationIsBoundedAndDisposalBeforeRevokeRemovesIt()=runTest{
        val parent=CoroutineScope(StandardTestDispatcher(testScheduler)+SupervisorJob());val session=SdkAudioSession(parent,{}){LeaseDriver()};val lease=session.acquireInputLease();var old=0;var current=0
        val first=lease.installInputShutdown{old++};assertEquals(AudioFailure.Limit,assertFailsWith<AudioException>{lease.installInputShutdown{}}.kind);first.close();lease.installInputShutdown{current++};lease.closeAndJoin();assertEquals(0,old);assertEquals(1,current)
        session.closeAndJoin();parent.cancel();parent.coroutineContext[Job]!!.join()
    }
    @Test fun deactivationDoesNotReRequestDelayedFocusDuringCancellationRollback()=runTest{
        val parent=CoroutineScope(StandardTestDispatcher(testScheduler)+SupervisorJob());val driver=LeaseDriver();val session=SdkAudioSession(parent,{}){driver};session.activate();driver.activated=false;driver.activationGate=CompletableDeferred()
        val pending=async{session.acquireInputLease()};runCurrent();session.deactivate();assertFailsWith<CancellationException>{pending.await()};assertFalse(driver.activated);assertEquals(0,session.pendingInputLeases);driver.activationGate!!.complete(Unit);session.closeAndJoin();parent.cancel();parent.coroutineContext[Job]!!.join()
    }

    @Test fun outputCannotReconfigurePolicyWhileExternalInputIsStopping()=runTest{
        val parent=CoroutineScope(StandardTestDispatcher(testScheduler)+SupervisorJob());val driver=LeaseDriver();val session=SdkAudioSession(parent,{}){driver};val lease=session.acquireInputLease();val entered=CompletableDeferred<Unit>();val permit=CompletableDeferred<Unit>()
        lease.installInputShutdown{entered.complete(Unit);permit.await()}
        val revoke=async{session.deactivate()};runCurrent();entered.await();val policyCalls=driver.inputPolicy.size
        val output=async{session.open(false){}};runCurrent();assertFalse(output.isCompleted);assertEquals(policyCalls,driver.inputPolicy.size);assertTrue(driver.activated)
        permit.complete(Unit);revoke.await();output.await();assertEquals(AudioSessionState.Active,session.state.value)
        session.closeAndJoin();parent.cancel();parent.coroutineContext[Job]!!.join()
    }

}
