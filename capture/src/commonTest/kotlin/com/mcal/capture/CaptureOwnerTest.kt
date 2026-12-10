package com.mcal.capture

import com.mcal.lifecycle.Lifecycle
import com.mcal.lifecycle.LifecycleState
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class CaptureOwnerTest {
    private class Devices : CaptureFactory {
        override val captureCapabilities=CaptureCapabilities(photo=true)
        val entered=CompletableDeferred<Unit>()
        val settled=CompletableDeferred<Unit>()
        val released=CompletableDeferred<Unit>()
        val closes=atomic(0)
        var preparing: (suspend () -> Unit)?=null
        override suspend fun prepareCapture(camera:Boolean,audio:Boolean,rearCamera:Boolean){
            entered.complete(Unit)
            try{preparing?.invoke()}finally{settled.complete(Unit)}
        }
        override fun camera(rear:Boolean):CameraPreview=object:CameraPreview{
            override val frame=MutableStateFlow<VideoFrame?>(VideoFrame(1,1,byteArrayOf(1,2,3,(-1).toByte()),1))
            override val error=MutableStateFlow<String?>(null)
            override suspend fun closeAndJoin(){assertEquals(1,closes.incrementAndGet());frame.value=null;released.complete(Unit)}
        }
        override suspend fun jpeg(frame:VideoFrame)=byteArrayOf(1)
        override fun record(output:CaptureOutput,request:CaptureRequest):CaptureRecording=error("unused")
    }
    private val preview=CaptureConfiguration(setOf(CaptureUseCase.Preview))
    @Test fun lifecycleDestroysOwnedCameraAndRejectsLateBindings()=runTest{withContext(Dispatchers.Default){
        val devices=Devices();val lifecycle=Lifecycle(LifecycleState.Resumed)
        val owner=CaptureOwner(CoroutineScope(coroutineContext),lifecycle,CaptureProvider(devices))
        try{
            val session=owner.bind(preview)
            withTimeout(3000){session.state.first{it.phase==CapturePhase.Ready}}
            assertNotNull(withTimeout(3000){session.frames.first{it!=null}})
            lifecycle.moveTo(LifecycleState.Destroyed)
            withTimeout(3000){devices.released.await()}
            owner.closeAndJoin();owner.closeAndJoin()
            assertEquals(1,devices.closes.value)
            assertEquals(CapturePhase.Closed,session.state.value.phase)
            assertEquals(CaptureErrorCode.Inactive,assertFailsWith<CaptureException>{owner.bind(preview)}.code)
        }finally{owner.closeAndJoin()}
    }}
    @Test fun closeCancelsAndJoinsPendingDevicePermission()=runTest{withContext(Dispatchers.Default){
        val devices=Devices().also{it.preparing={awaitCancellation()}}
        val owner=CaptureOwner(CoroutineScope(coroutineContext),Lifecycle(LifecycleState.Resumed),CaptureProvider(devices))
        try{
            owner.bind(preview)
            withTimeout(3000){devices.entered.await()}
            withTimeout(3000){owner.closeAndJoin()}
            assertTrue(devices.settled.isCompleted)
            assertEquals(0,devices.closes.value)
        }finally{owner.closeAndJoin()}
    }}
    @Test fun deviceCallbacksCannotReenterTheirOwner()=runTest{withContext(Dispatchers.Default){
        val devices=Devices()
        val owner=CaptureOwner(CoroutineScope(coroutineContext),Lifecycle(LifecycleState.Resumed),CaptureProvider(devices))
        devices.preparing={
            assertEquals(CaptureErrorCode.Configuration,assertFailsWith<CaptureException>{owner.bind(preview)}.code)
            assertEquals(CaptureErrorCode.Configuration,assertFailsWith<CaptureException>{owner.closeAndJoin()}.code)
        }
        try{
            val session=owner.bind(preview)
            withTimeout(3000){session.state.first{it.phase==CapturePhase.Ready}}
            owner.closeAndJoin();assertEquals(1,devices.closes.value)
        }finally{owner.closeAndJoin()}
    }}
}
