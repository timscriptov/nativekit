@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, com.mcal.webview.WebViewHostApi::class)
package com.mcal.platform

import com.mcal.ui.*
import com.mcal.ui.runtime.*
import com.mcal.ui.layout.Arrangement
import com.mcal.ui.unit.dp
import com.mcal.input.InputDispatcher
import com.mcal.lifecycle.*
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.renderer.UiPixels
import com.mcal.ui.runtime.UiScene
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.test.*

private class ImageTestContext:AbstractCoroutineContextElement(Key){companion object Key:CoroutineContext.Key<ImageTestContext>}
private class TestImageRuntime(val path:String):AbstractCoroutineContextElement(Key){companion object Key:CoroutineContext.Key<TestImageRuntime>}
private class Binding:WindowImageBinding {
    override val context=ImageTestContext();var closes=0;var beforeClose:()->Unit={}
    val pixels=UiPixels(1,1,byteArrayOf(1,2,3,128.toByte()),1,"owned")
    override fun resolve(source:String):UiPixels?=pixels.takeIf{source=="owned"}
    override suspend fun closeAndJoin(){beforeClose();closes++}
}
class WindowImageResourcesTest {
    private val identity=ApplicationIdentity("com.nativekit.image.host.test","account")
    @Test fun windowContextAndResolverDelegateWithoutAnotherPixelCopy()=runTest {
        val lifecycle=Lifecycle(LifecycleState.Started);val binding=Binding()
        val images=WindowImageResources(backgroundScope,lifecycle,identity){_,_,actual->assertEquals(identity,actual);binding};images.open()
        val scene=UiScene(UiTextMeasurer{_,_->1f});val window=ApplicationWindow(scene,InputDispatcher(),backgroundScope,lifecycle,imageResources=images,requestClose={})
        assertSame(binding.context,window.scope.coroutineContext[ImageTestContext]);assertSame(binding.pixels,window.resolveImage("owned"));assertSame(binding.pixels,window.resolveImage("owned"))
        var fallback=0;window.images={fallback++;null};assertSame(binding.pixels,window.resolveImage("owned"));assertEquals(0,fallback);assertNull(window.resolveImage("other"));assertEquals(1,fallback)
        scene.closeAndJoin();images.closeAndJoin();lifecycle.moveTo(LifecycleState.Destroyed);assertEquals(1,binding.closes)
    }
    @Test fun terminalWindowCancellationStopsImagesButDefersBackendUntilSceneFinalizersJoin()=runTest {
        val parent=SupervisorJob(coroutineContext[Job]);val scope=CoroutineScope(coroutineContext+parent);val life=Lifecycle(LifecycleState.Started);val binding=Binding();lateinit var imageLife:Lifecycle
        val images=WindowImageResources(scope,life,identity){_,lifecycle,_->imageLife=lifecycle;binding};images.open()
        val scene=UiScene(UiTextMeasurer{_,_->1f});val window=ApplicationWindow(scene,InputDispatcher(),scope,life,imageResources=images,requestClose={})
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();var sceneJoined=false
        window.setContent{LaunchedEffect("cleanup"){try{awaitCancellation()}finally{withContext(NonCancellable){entered.complete(Unit);release.await()}}}}
        scene.prepare(100f,100f);runCurrent();scene.close();images.stop();life.moveTo(LifecycleState.Destroyed);scope.cancel();entered.await()
        assertEquals(LifecycleState.Created,imageLife.state.value);assertNull(images.resolve("owned"));assertEquals(0,binding.closes)
        binding.beforeClose={assertTrue(sceneJoined)};release.complete(Unit);parent.join();scene.closeAndJoin();sceneJoined=true
        assertEquals(0,binding.closes);images.closeAndJoin();assertEquals(1,binding.closes);assertEquals(LifecycleState.Destroyed,imageLife.state.value)
    }
    @Test fun cancelledStartupJoinsLateAcquisitionAndClosesItExactlyOnce()=runTest {
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();val binding=Binding()
        val images=WindowImageResources(backgroundScope,Lifecycle(),identity){_,_,_->entered.complete(Unit);release.await();binding}
        val opening=launch{images.open()};entered.await();opening.cancel();runCurrent();assertFalse(opening.isCompleted)
        release.complete(Unit);opening.join();images.closeAndJoin();images.closeAndJoin();assertEquals(1,binding.closes)
    }
    @Test fun supplementalRuntimeContextReachesAcquisitionAndWindowWithoutChangingParent()=runTest {
        val parentRuntime=TestImageRuntime("parent-runtime");val selected=TestImageRuntime("window-runtime")
        val parent=CoroutineScope(backgroundScope.coroutineContext+parentRuntime);val binding=Binding()
        val resources=WindowImageResources(parent,Lifecycle(LifecycleState.Started),identity,imageContext=selected){scope,_,_->
            assertSame(selected,scope.coroutineContext[TestImageRuntime]);binding
        }
        try{resources.open();assertSame(selected,resources.context[TestImageRuntime]);assertSame(binding.context,resources.context[ImageTestContext]);assertSame(parentRuntime,parent.coroutineContext[TestImageRuntime])}
        finally{resources.closeAndJoin()}
    }
    @Test fun runtimeSupplementCannotReplaceUiDispatcherOrOwnershipJob()=runTest {
        val foreign=SupervisorJob()
        try{assertFailsWith<IllegalArgumentException>{WindowImageResources(backgroundScope,Lifecycle(),identity,imageContext=foreign)}}finally{foreign.cancel()}
        val dispatcher=checkNotNull(coroutineContext[kotlin.coroutines.ContinuationInterceptor])
        assertFailsWith<IllegalArgumentException>{WindowImageResources(backgroundScope,Lifecycle(),identity,imageContext=dispatcher)}
    }


}
