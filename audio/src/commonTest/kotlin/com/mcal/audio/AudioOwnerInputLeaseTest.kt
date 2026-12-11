@file:OptIn(AudioHostApi::class,kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.mcal.audio

import com.mcal.lifecycle.Lifecycle
import com.mcal.lifecycle.LifecycleState
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

private class LeaseRuntime(dispatcher:CoroutineDispatcher,val driver:LeaseDriver=LeaseDriver()):AudioRuntime {
    private val scope=CoroutineScope(dispatcher+SupervisorJob())
    var closed=false;var inputOpens=0
    lateinit var notify:(AudioSessionState)->Unit
    override val session=SdkAudioSession(scope,{}){notify=it;driver}
    override val capabilities=AudioCapabilities(true,true,true,true,false)
    override suspend fun devices(refresh:Boolean)=AudioDeviceCatalog(1,"test",emptyList(),false)
    override suspend fun activate():Boolean{session.activate();return true}
    override suspend fun openInput(options:AudioStreamOptions):AudioInput{inputOpens++;error("An input policy lease must not open PCM")}
    override suspend fun openOutput(options:AudioStreamOptions):AudioOutput=error("No PCM output")
    override suspend fun openMixer(options:AudioMixerOptions):AudioMixer=error("No mixer")
    override fun nowNanos():Long=0
    override suspend fun closeAndJoin(){if(closed)return;closed=true;try{session.closeAndJoin()}finally{scope.cancel();scope.coroutineContext[Job]!!.join()}}
}
class AudioOwnerInputLeaseTest {
    @Test fun facadeOwnsOneSmallRuntimeAndRepeatedCloseDoesNotAccumulateResources()=runTest{
        val dispatcher=StandardTestDispatcher(testScheduler);val parent=CoroutineScope(dispatcher+SupervisorJob());val lifecycle=Lifecycle(LifecycleState.Resumed);val owner=AudioOwner(parent,lifecycle);val opened=ArrayList<LeaseRuntime>()
        owner.runtimeFactory={options->assertEquals(1,options.maximumStreams);assertEquals(65536,options.maximumBufferBytes);LeaseRuntime(dispatcher).also{opened+=it}}
        repeat(128){val lease=owner.acquireInputSession();assertTrue(lease.active.value);assertEquals(1,owner.retainedRuntimeCount);lease.closeAndJoin();lease.closeAndJoin();assertFalse(lease.active.value);assertEquals(0,owner.retainedRuntimeCount)}
        assertEquals(128,opened.size);assertTrue(opened.all{it.closed&&it.inputOpens==0});owner.closeAndJoin();parent.cancel();parent.coroutineContext[Job]!!.join()
    }
    @Test fun deniedOwnerPermissionOpensNoRuntimeAndLeavesNoPhantomLease()=runTest{
        val dispatcher=StandardTestDispatcher(testScheduler);val parent=CoroutineScope(dispatcher+SupervisorJob());val owner=AudioOwner(parent,Lifecycle(LifecycleState.Resumed),requestInputPermission={throw AudioException(AudioFailure.PermissionDenied,"denied")});var opens=0
        owner.runtimeFactory={opens++;LeaseRuntime(dispatcher)}
        repeat(128){assertEquals(AudioFailure.PermissionDenied,assertFailsWith<AudioException>{owner.acquireInputSession()}.kind)}
        assertEquals(0,opens);assertEquals(0,owner.retainedRuntimeCount);owner.closeAndJoin();parent.cancel();parent.coroutineContext[Job]!!.join()
    }
    @Test fun stopCancelsPendingPermissionAndResumeCannotOpenBeforeTheOldEpochJoined()=runTest{
        val dispatcher=StandardTestDispatcher(testScheduler);val parent=CoroutineScope(dispatcher+SupervisorJob());val lifecycle=Lifecycle(LifecycleState.Resumed);val grant=CompletableDeferred<Unit>();var requests=0;var opens=0
        val owner=AudioOwner(parent,lifecycle,requestInputPermission={requests++;if(requests==1)grant.await()})
        owner.runtimeFactory={opens++;LeaseRuntime(dispatcher)}
        val pending=async{owner.acquireInputSession()};runCurrent();lifecycle.moveTo(LifecycleState.Created);runCurrent();assertFailsWith<CancellationException>{pending.await()};grant.complete(Unit);runCurrent();assertEquals(0,opens)
        lifecycle.moveTo(LifecycleState.Resumed);val lease=owner.acquireInputSession();assertTrue(lease.active.value);lifecycle.moveTo(LifecycleState.Created);assertFalse(lease.active.value);runCurrent();lease.closeAndJoin();assertEquals(0,owner.retainedRuntimeCount)
        owner.closeAndJoin();parent.cancel();parent.coroutineContext[Job]!!.join()
    }
    @Test fun osInterruptionRetiresFacadeAndClosesItsRuntimeWithoutWaitingForWindowDestruction()=runTest{
        val dispatcher=StandardTestDispatcher(testScheduler);val parent=CoroutineScope(dispatcher+SupervisorJob());val owner=AudioOwner(parent,Lifecycle(LifecycleState.Resumed));lateinit var runtime:LeaseRuntime
        owner.runtimeFactory={LeaseRuntime(dispatcher).also{runtime=it}}
        val lease=owner.acquireInputSession();runtime.notify(AudioSessionState.Interrupted(false));runCurrent();assertFalse(lease.active.value);lease.closeAndJoin();assertTrue(runtime.closed);assertEquals(0,owner.retainedRuntimeCount)
        owner.closeAndJoin();parent.cancel();parent.coroutineContext[Job]!!.join()
    }
    @Test fun parentCancellationJoinsActiveFacadeResources()=runTest{
        val dispatcher=StandardTestDispatcher(testScheduler);val parent=CoroutineScope(dispatcher+SupervisorJob());val owner=AudioOwner(parent,Lifecycle(LifecycleState.Resumed));lateinit var runtime:LeaseRuntime
        owner.runtimeFactory={LeaseRuntime(dispatcher).also{runtime=it}};val lease=owner.acquireInputSession();parent.cancel();owner.closeAndJoin();parent.coroutineContext[Job]!!.join()
        assertFalse(lease.active.value);assertTrue(runtime.closed);assertEquals(0,owner.retainedRuntimeCount)
    }
    @Test fun windowFacadeLeaseBudgetIsReleasedOnClose()=runTest{
        val dispatcher=StandardTestDispatcher(testScheduler);val parent=CoroutineScope(dispatcher+SupervisorJob());val owner=AudioOwner(parent,Lifecycle(LifecycleState.Resumed));val opened=ArrayList<LeaseRuntime>()
        owner.runtimeFactory={LeaseRuntime(dispatcher).also{opened+=it}};val leases=List(64){owner.acquireInputSession()};assertEquals(AudioFailure.Limit,assertFailsWith<AudioException>{owner.acquireInputSession()}.kind)
        leases.forEach{it.closeAndJoin()};assertEquals(0,owner.retainedRuntimeCount);assertTrue(opened.all{it.closed});owner.acquireInputSession().closeAndJoin();owner.closeAndJoin();parent.cancel();parent.coroutineContext[Job]!!.join()
    }
    @Test fun facadeForwardsShutdownAndLifecycleCloseWaitsForCaptureStop()=runTest{
        val dispatcher=StandardTestDispatcher(testScheduler);val parent=CoroutineScope(dispatcher+SupervisorJob());val lifecycle=Lifecycle(LifecycleState.Resumed);val owner=AudioOwner(parent,lifecycle);lateinit var runtime:LeaseRuntime
        owner.runtimeFactory={LeaseRuntime(dispatcher).also{runtime=it}};val lease=owner.acquireInputSession();val entered=CompletableDeferred<Unit>();val permit=CompletableDeferred<Unit>();var stops=0
        val registration=lease.installInputShutdown{
            stops++;entered.complete(Unit)
            assertEquals(AudioFailure.InvalidInput,assertFailsWith<AudioException>{lease.closeAndJoin()}.kind)
            assertEquals(AudioFailure.InvalidInput,assertFailsWith<AudioException>{owner.closeAndJoin()}.kind)
            permit.await()
        }
        lifecycle.moveTo(LifecycleState.Created);assertFalse(lease.active.value);runCurrent();entered.await();assertTrue(runtime.driver.activated);assertFalse(runtime.closed)
        registration.close();val closing=async{lease.closeAndJoin()};runCurrent();assertFalse(closing.isCompleted);permit.complete(Unit);closing.await();assertEquals(1,stops);assertTrue(runtime.closed);assertEquals(0,owner.retainedRuntimeCount)
        owner.closeAndJoin();parent.cancel();parent.coroutineContext[Job]!!.join()
    }

}
