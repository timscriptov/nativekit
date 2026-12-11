@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.mcal.image.ui

import com.mcal.assets.*
import com.mcal.image.*
import com.mcal.lifecycle.*
import com.mcal.rhi.*
import com.mcal.ui.geometry.UiRect
import com.mcal.ui.renderer.GraphicsCanvas
import com.mcal.ui.widget.UiImage
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.*
import kotlin.test.*

internal val smallLimits=ImageLimits(maxEncodedBytes=64,maxDecodeBytes=128,maxDimension=1,maxFrames=4,maxFrameDurationMillis=1000)
internal class ManualImageClock:ImageUiClock {
    private var time=0L;private val ticks=Channel<Long>(1)
    override fun now()=time
    override suspend fun frame():Long=ticks.receive().also{time=it}
    fun tick(milliseconds:Long){check(ticks.trySend(milliseconds*1_000_000).isSuccess)}
}
internal class FakeImageBackend(var animated:Boolean=true):ImageUiBackend {
    var opens=0;var closes=0;var resets=0;var closed=0
    var opening:(suspend ()->Unit)?=null
    var closing:(suspend ()->Unit)?=null
    override suspend fun open(source:AssetSource,policy:AssetPolicy):ImageUiLease {
        opens++;var index=0
        val lease=object:ImageUiLease {
            override val info=ImageInfo(1,1,animated,if(animated)ImageFormat.Gif else ImageFormat.Png)
            override suspend fun next():DecodedUiFrame? {if(index>=(if(animated)2 else 1))return null;val red=if((source as? AssetSource.File)?.path=="second")90 else if(index==0)10 else 30;index++;return DecodedUiFrame(byteArrayOf(red.toByte(),20,40,128.toByte()),20)}
            override suspend fun reset(){resets++;index=0}
            override suspend fun closeAndJoin(){closing?.invoke();closes++}
        }
        try{opening?.invoke();currentCoroutineContext().ensureActive();return lease}
        catch(error:Throwable){withContext(NonCancellable){lease.closeAndJoin()};throw error}
    }
    override suspend fun closeAndJoin(){closed++}
}
internal class ImageCommands:CommandBuffer {
    val pixels=mutableListOf<DrawCommand.Pixels>()
    override fun beginPass(pass:RenderPass){};override fun endPass(){}
    override fun submit(command:DrawCommand){if(command is DrawCommand.Pixels)pixels.add(command)}
}
class ImageUiOwnerTest {
    @Test fun straightRgbaIsResolvedUnderStableOpaqueIdentityAndClearedOnCancel()=runTest {
        val backend=FakeImageBackend(false);val lifecycle=Lifecycle(LifecycleState.Started);val clock=ManualImageClock()
        val owner=ImageUiOwner(this,lifecycle,backend,smallLimits,1,clock);var image:UiImage?=null
        val request=launch{owner.present(AssetSource.Network("https://example.test/secret?token=hidden",partition="private"),AssetPolicy.Bypass,true,ImagePlayback.Once){if(it is ImageUiUpdate.Ready)image=it.image}}
        runCurrent();val descriptor=checkNotNull(image);assertFalse("secret" in descriptor.source)
        val commands=ImageCommands();GraphicsCanvas(commands,owner::resolve).image(descriptor,UiRect(0f,0f,1f,1f),-1)
        assertContentEquals(byteArrayOf(10,20,40,128.toByte()),commands.pixels.single().rgba)
        request.cancelAndJoin();assertNull(owner.resolve(descriptor.source));assertEquals(1,backend.closes)
        owner.closeAndJoin();owner.closeAndJoin();assertEquals(1,backend.closed)
    }
    @Test fun repeatUsesOneLeaseAndExplicitClockAndKeepsStableResourceWithNewFrameSerials()=runTest {
        val backend=FakeImageBackend();val clock=ManualImageClock();val owner=ImageUiOwner(this,Lifecycle(LifecycleState.Started),backend,smallLimits,1,clock)
        val frames=mutableListOf<Pair<String,Long>>()
        val request=launch{owner.present(AssetSource.Bytes(byteArrayOf(1)),AssetPolicy.Bypass,true,ImagePlayback.Repeat(2)){if(it is ImageUiUpdate.Ready)frames.add(it.image.source to checkNotNull(owner.resolve(it.image.source)).serial)}}
        runCurrent();for(ms in listOf(20L,40L,60L,80L)){clock.tick(ms);runCurrent()}
        assertEquals(4,frames.size);assertEquals(1,frames.map{it.first}.distinct().size);assertEquals(listOf(1L,2L,3L,4L),frames.map{it.second})
        assertEquals(1,backend.opens);assertEquals(1,backend.resets);assertEquals(0,backend.closes)
        request.cancelAndJoin();owner.closeAndJoin();assertEquals(1,backend.closes)
    }
    @Test fun ownerCloseJoinsLateAcquisitionAndNeverPublishesIt()=runTest {
        val backend=FakeImageBackend(false);val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        backend.opening={entered.complete(Unit);withContext(NonCancellable){release.await()}}
        val owner=ImageUiOwner(this,Lifecycle(LifecycleState.Started),backend,smallLimits,1,ManualImageClock());var ready=0
        val request=launch{owner.present(AssetSource.Bytes(byteArrayOf(1)),AssetPolicy.Bypass,true,ImagePlayback.Once){if(it is ImageUiUpdate.Ready)ready++}}
        entered.await();owner.dispose();val close=async{owner.closeAndJoin()};runCurrent();assertFalse(close.isCompleted)
        release.complete(Unit);close.await();request.join();assertEquals(0,ready);assertEquals(1,backend.closes);assertEquals(1,backend.closed)
    }
    @Test fun stopClearsPixelsImmediatelyAndJoinsTheSequenceEvenAcrossRapidResume()=runTest {
        val lifecycle=Lifecycle(LifecycleState.Started);val backend=FakeImageBackend();val clock=ManualImageClock();val owner=ImageUiOwner(this,lifecycle,backend,smallLimits,1,clock)
        var image:UiImage?=null;val request=launch{owner.present(AssetSource.Bytes(byteArrayOf(1)),AssetPolicy.Bypass,true,ImagePlayback.Forever){if(it is ImageUiUpdate.Ready)image=it.image}}
        runCurrent();val resource=checkNotNull(image).source;lifecycle.moveTo(LifecycleState.Created);assertNull(owner.resolve(resource));lifecycle.moveTo(LifecycleState.Started)
        request.join();assertEquals(1,backend.closes);assertEquals(1,backend.opens);owner.closeAndJoin()
    }
    @Test fun fullRegistryRejectsBeforeAnotherLoadAndRetiresItsBudgetOnDisposal()=runTest {
        val backend=FakeImageBackend(false);val owner=ImageUiOwner(this,Lifecycle(LifecycleState.Started),backend,smallLimits,1,ManualImageClock())
        val first=launch{owner.present(AssetSource.Bytes(byteArrayOf(1)),AssetPolicy.Bypass,true,ImagePlayback.Once){}}
        runCurrent();var failure:AsyncImageFailure?=null
        owner.present(AssetSource.Bytes(byteArrayOf(2)),AssetPolicy.Bypass,true,ImagePlayback.Once){if(it is ImageUiUpdate.Failed)failure=it.failure}
        assertEquals(AsyncImageFailure.CapacityOrDecode,failure);assertEquals(1,backend.opens)
        first.cancelAndJoin();owner.closeAndJoin();assertEquals(1,backend.closes)
    }

    @Test fun parentWindowCancellationAlsoOwnsJoinedBackendCleanup()=runTest {
        val parent=SupervisorJob(coroutineContext[Job]);val window=CoroutineScope(coroutineContext+parent);val backend=FakeImageBackend(false)
        val owner=ImageUiOwner(window,Lifecycle(LifecycleState.Started),backend,smallLimits,1,ManualImageClock())
        val loading=launch{owner.present(AssetSource.Bytes(byteArrayOf(1)),AssetPolicy.Bypass,true,ImagePlayback.Once){}}
        runCurrent();parent.cancelAndJoin();loading.join();assertEquals(1,backend.closes);assertEquals(1,backend.closed)
        owner.closeAndJoin();assertEquals(1,backend.closed)
    }

}
