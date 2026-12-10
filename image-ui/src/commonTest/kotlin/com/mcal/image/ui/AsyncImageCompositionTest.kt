@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.mcal.image.ui
import com.mcal.assets.*
import com.mcal.lifecycle.*
import com.mcal.ui.layout.UiModifier
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.renderer.GraphicsCanvas
import com.mcal.ui.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

class AsyncImageCompositionTest {
    @Test fun frameRecompositionDoesNotReloadOrComposeSiblingsAndChangedRequestsRetireOldResources()=runTest {
        val lifecycle=Lifecycle(LifecycleState.Started);val backend=FakeImageBackend();val clock=ManualImageClock()
        val images=ImageUiOwner(this,lifecycle,backend,smallLimits,2,clock)
        val composition=UiCompositionOwner(lifecycle,coroutineContext+images)
        val scene=UiScene(UiTextMeasurer{text,_->text.length*8f});scene.attachOwner(composition)
        val source=mutableStateOf<AssetSource>(AssetSource.File("first"));var siblings=0
        scene.setContent {Column("image"){AsyncImage(source.value,"private-url?token=never-in-diagnostics",UiModifier().size(20f))};Column("sibling"){siblings++;Text("unaffected")}}
        scene.prepare(100f,100f);runCurrent();scene.prepare(100f,100f)
        val first=ImageCommands();scene.draw(GraphicsCanvas(first,images::resolve));val previous=first.pixels.single().source
        clock.tick(20);runCurrent();scene.prepare(100f,100f)
        assertEquals(1,siblings);assertEquals(1,backend.opens)
        val second=ImageCommands();scene.draw(GraphicsCanvas(second,images::resolve));assertEquals(previous,second.pixels.single().source);assertEquals(2L,second.pixels.single().serial)
        assertTrue(scene.diagnosticTree().nodes.none{"private-url" in it.key||"token=" in it.key})
        source.value=AssetSource.File("second");scene.prepare(100f,100f);runCurrent();scene.prepare(100f,100f)
        assertNull(images.resolve(previous));assertEquals(2,backend.opens);assertEquals(1,backend.closes);assertEquals(1,siblings)
        val changed=ImageCommands();scene.draw(GraphicsCanvas(changed,images::resolve));assertEquals(90,changed.pixels.single().rgba[0].toInt())
        scene.closeAndJoin();images.closeAndJoin();assertEquals(2,backend.closes)
    }
    @Test fun invisibleWidgetDoesNotLoadAndConditionalRemovalCancelsItsEffect()=runTest {
        val lifecycle=Lifecycle(LifecycleState.Started);val backend=FakeImageBackend(false);val images=ImageUiOwner(this,lifecycle,backend,smallLimits,1,ManualImageClock())
        val scene=UiScene(UiTextMeasurer{_,_->8f});scene.attachOwner(UiCompositionOwner(lifecycle,coroutineContext+images))
        val visible=mutableStateOf(false);val exists=mutableStateOf(true)
        val source=AssetSource.Bytes(byteArrayOf(1))
        scene.setContent{if(exists.value)AsyncImage(source,"key",visible=visible.value)}
        scene.prepare(100f,100f);runCurrent();assertEquals(0,backend.opens);assertFalse(scene.needsAnimationFrame)
        visible.value=true;scene.prepare(100f,100f);runCurrent();scene.prepare(100f,100f);assertEquals(1,backend.opens)
        exists.value=false;scene.prepare(100f,100f);runCurrent();assertEquals(1,backend.closes)
        scene.closeAndJoin();images.closeAndJoin()
    }
    @Test fun structurallyEqualNetworkHeadersDoNotChangeGenerationOrExposeCredentials() {
        val tracker=WidgetImageRequest()
        val a=AssetSource.Network("https://example.test/secret?token=secret",com.mcal.net.HttpHeaders(listOf("authorization" to "Bearer secret")),"account")
        val b=AssetSource.Network(a.url,com.mcal.net.HttpHeaders(a.headers.entries),a.partition)
        val one=tracker.select(a,AssetPolicy.CacheFirst,true,true,ImagePlayback.Once)
        assertEquals(one,tracker.select(b,AssetPolicy.CacheFirst,true,true,ImagePlayback.Once))
        assertNotEquals(one,tracker.select(b,AssetPolicy.CacheFirst,true,true,ImagePlayback.Forever))
        assertFalse("secret" in privateWidgetKey(a.url))
    }
    @Test fun keyedReorderKeepsBothRunningResourcesWithoutAnotherDecode()=runTest {
        val lifecycle=Lifecycle(LifecycleState.Started);val backend=FakeImageBackend(false);val images=ImageUiOwner(this,lifecycle,backend,smallLimits,2,ManualImageClock())
        val scene=UiScene(UiTextMeasurer{_,_->8f});scene.attachOwner(UiCompositionOwner(lifecycle,coroutineContext+images))
        val order=mutableStateOf(listOf("first","second"))
        scene.setContent {Column("images"){for(key in order.value)AsyncImage(AssetSource.File(key),key,UiModifier().size(20f))}}
        scene.prepare(100f,100f);runCurrent();scene.prepare(100f,100f)
        val before=ImageCommands();scene.draw(GraphicsCanvas(before,images::resolve));val identities=before.pixels.associate{it.rgba[0] to it.source}
        order.value=listOf("second","first");scene.prepare(100f,100f);runCurrent();scene.prepare(100f,100f)
        val after=ImageCommands();scene.draw(GraphicsCanvas(after,images::resolve));assertEquals(identities,after.pixels.associate{it.rgba[0] to it.source});assertEquals(2,backend.opens);assertEquals(0,backend.closes)
        scene.closeAndJoin();images.closeAndJoin();assertEquals(2,backend.closes)
    }

}
