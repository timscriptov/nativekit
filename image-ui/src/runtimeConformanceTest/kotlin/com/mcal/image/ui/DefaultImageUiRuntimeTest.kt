package com.mcal.image.ui
import com.mcal.assets.*
import com.mcal.image.*
import com.mcal.lifecycle.*
import com.mcal.ui.geometry.UiRect
import com.mcal.ui.renderer.GraphicsCanvas
import com.mcal.ui.widget.UiImage
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

/** Opt-in fresh native/browser runtime gate: imageUiRuntimeTests=true. */
class DefaultImageUiRuntimeTest {
    private fun png()="89504e470d0a1a0a0000000d49484452000000010000000108060000001f15c4890000000d49444154789c63f8cfc0d00000048101802c55ceb00000000049454e44ae426082".chunked(2).map{it.toInt(16).toByte()}.toByteArray()
    @Test fun sdkFactoriesResolveStraightAlphaAndResetTheRealSequence()=runTest {
        val limits=ImageLimits(maxEncodedBytes=1024,maxDecodeBytes=4096,maxDimension=1,maxFrames=2)
        val bytes=AssetBytes(png());val sequence=ImageSequence.open(bytes,limits)
        try{val first=checkNotNull(sequence.nextFrame());assertContentEquals(byteArrayOf(255.toByte(),0,0,128.toByte()),first.rgba());assertNull(sequence.nextFrame());sequence.reset();assertContentEquals(first.rgba(),checkNotNull(sequence.nextFrame()).rgba())}finally{sequence.closeAndJoin()}
        val owner=ImageUiOwner.open(this,Lifecycle(LifecycleState.Started),"com.nativekit.image.ui.test","runtime-account",AssetLimits(maximumAssetBytes=1024,memoryCacheBytes=0,diskCacheBytes=0),limits,16_384,1)
        val ready=CompletableDeferred<UiImage>();val loading=launch{owner.present(AssetSource.Bytes(png()),AssetPolicy.Bypass,true,ImagePlayback.Once){when(it){is ImageUiUpdate.Ready->ready.complete(it.image);is ImageUiUpdate.Failed->ready.completeExceptionally(AssertionError("SDK image failed: ${it.failure}"));else->Unit}}}
        try{val image=ready.await();val commands=ImageCommands();GraphicsCanvas(commands,owner::resolve).image(image,UiRect(0f,0f,1f,1f),-1);assertContentEquals(byteArrayOf(255.toByte(),0,0,128.toByte()),commands.pixels.single().rgba)}finally{loading.cancelAndJoin();owner.closeAndJoin()}
    }
}
