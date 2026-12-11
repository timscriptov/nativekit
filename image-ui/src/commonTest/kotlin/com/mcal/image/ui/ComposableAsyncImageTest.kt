@file:OptIn(com.mcal.ui.InternalUiApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.mcal.image.ui

import com.mcal.assets.AssetSource
import com.mcal.lifecycle.Lifecycle
import com.mcal.lifecycle.LifecycleState
import com.mcal.ui.Column
import com.mcal.ui.Modifier
import com.mcal.ui.Text
import com.mcal.ui.platform.testTag
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.renderer.GraphicsCanvas
import com.mcal.ui.runtime.Composable
import com.mcal.ui.runtime.UiCompositionOwner
import com.mcal.ui.runtime.UiScene
import com.mcal.ui.runtime.mutableStateOf
import com.mcal.ui.runtime.internal.CompositionBridge
import com.mcal.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

// Neither extracted function has a UiScope receiver or accepts a backend composition key.
@Composable
private fun ExtractedImage(source: AssetSource) { AsyncImage(source, Modifier.size(20.dp)) }

@Composable
private fun ExtractedImageSlots(source: AssetSource) {
    AsyncImage(source, Modifier.size(20.dp),
        loading = { Text("Loading", Modifier.testTag("loading")) },
        error = { failure -> Text(failure.name, Modifier.testTag("failure")) })
}

// Thirty-two ordinary component/container levels deliberately exceed the old explicit-key bound.
// This read-only SPI observation proves the precondition; AsyncImage receives no caller key.
@Composable
private fun DeeplyNestedImage(depth: Int, source: AssetSource, pathLengths: MutableList<Int>) {
    Column(Modifier.size(20.dp)) {
        if (depth == 0) {
            pathLengths.add(CompositionBridge.scopedKey("image").length)
            AsyncImage(source, Modifier.size(20.dp))
        } else DeeplyNestedImage(depth - 1, source, pathLengths)
    }
}

class ComposableAsyncImageTest {
    @Test fun disposedOwnerDoesNotRestartActiveComposableImage() = runTest {
        val lifecycle = Lifecycle(LifecycleState.Started)
        val backend = FakeImageBackend(false)
        val images = ImageUiOwner(this, lifecycle, backend, smallLimits, 1, ManualImageClock())
        val scene = UiScene(UiTextMeasurer { text, _ -> text.length * 8f })
        scene.attachOwner(UiCompositionOwner(lifecycle, coroutineContext + images))
        try {
            scene.setComposableContent { ExtractedImage(AssetSource.File("first")) }
            scene.prepare(100f, 100f); runCurrent()
            assertEquals(1, backend.opens)
            images.dispose(); runCurrent()
            assertEquals(1, backend.opens)
            assertEquals(1, backend.closes)
        } finally { scene.closeAndJoin(); images.closeAndJoin() }
    }

    @Test fun backendCancellationDoesNotRetryComposableImage() = runTest {
        val lifecycle = Lifecycle(LifecycleState.Started)
        val backend = FakeImageBackend(false).also { it.opening = { throw CancellationException("backend cancelled") } }
        val images = ImageUiOwner(this, lifecycle, backend, smallLimits, 1, ManualImageClock())
        val scene = UiScene(UiTextMeasurer { text, _ -> text.length * 8f })
        scene.attachOwner(UiCompositionOwner(lifecycle, coroutineContext + images))
        try {
            scene.setComposableContent { ExtractedImage(AssetSource.File("first")) }
            scene.prepare(100f, 100f); runCurrent()
            assertEquals(1, backend.opens)
            assertEquals(1, backend.closes)
        } finally { scene.closeAndJoin(); images.closeAndJoin() }
    }

    @Test fun ordinaryImageRestartsOnlyAfterStartedAndJoinedCleanup() = runTest {
        val lifecycle = Lifecycle(LifecycleState.Created)
        val backend = FakeImageBackend(false)
        val releaseClose = CompletableDeferred<Unit>()
        val closeEntered = CompletableDeferred<Unit>()
        backend.closing = { closeEntered.complete(Unit); releaseClose.await() }
        val images = ImageUiOwner(this, lifecycle, backend, smallLimits, 1, ManualImageClock())
        val scene = UiScene(UiTextMeasurer { text, _ -> text.length * 8f })
        scene.attachOwner(UiCompositionOwner(lifecycle, coroutineContext + images))
        val visible = mutableStateOf(true)
        val mounted = mutableStateOf(true)
        val source = AssetSource.File("first")
        try {
            scene.setComposableContent { if (mounted.value) AsyncImage(source, Modifier.size(20.dp), visible = visible.value) }
            scene.prepare(100f, 100f); runCurrent()
            assertEquals(0, backend.opens)
            lifecycle.moveTo(LifecycleState.Started); runCurrent(); scene.prepare(100f, 100f)
            assertEquals(1, backend.opens)
            val initial = ImageCommands(); scene.draw(GraphicsCanvas(initial, images::resolve))
            assertEquals(1, initial.pixels.size)
            lifecycle.moveTo(LifecycleState.Created)
            lifecycle.moveTo(LifecycleState.Started)
            runCurrent(); assertTrue(closeEntered.isCompleted)
            assertEquals(1, backend.opens, "Restart must wait for the old lease to close")
            releaseClose.complete(Unit); runCurrent(); scene.prepare(100f, 100f)
            assertEquals(1, backend.closes); assertEquals(2, backend.opens)
            val resumed = ImageCommands(); scene.draw(GraphicsCanvas(resumed, images::resolve))
            assertEquals(1, resumed.pixels.size)
            visible.value = false; scene.prepare(100f, 100f); runCurrent()
            lifecycle.moveTo(LifecycleState.Created); lifecycle.moveTo(LifecycleState.Started); runCurrent()
            assertEquals(2, backend.opens, "Hidden content must not restart")
            mounted.value = false; scene.prepare(100f, 100f); runCurrent()
            lifecycle.moveTo(LifecycleState.Created); lifecycle.moveTo(LifecycleState.Started); runCurrent()
            assertEquals(2, backend.opens, "Removed content must not restart")
        } finally { releaseClose.complete(Unit); scene.closeAndJoin(); images.closeAndJoin() }
    }

    @Test fun deepOrdinaryComponentsLoadDistinctImagesAndRetireOnlyTheRemovedCallWithoutExplicitKeys() = runTest {
        val lifecycle = Lifecycle(LifecycleState.Started)
        val backend = FakeImageBackend(false)
        val images = ImageUiOwner(this, lifecycle, backend, smallLimits, 2, ManualImageClock())
        val scene = UiScene(UiTextMeasurer { text, _ -> text.length * 8f })
        scene.attachOwner(UiCompositionOwner(lifecycle, coroutineContext + images))
        val firstVisible = mutableStateOf(true); val pathLengths = mutableListOf<Int>()
        val first = AssetSource.File("first"); val second = AssetSource.File("second")
        try {
            scene.setComposableContent {
                if (firstVisible.value) DeeplyNestedImage(32, first, pathLengths)
                DeeplyNestedImage(32, second, pathLengths)
            }
            scene.prepare(100f, 100f); runCurrent(); scene.prepare(100f, 100f)
            assertTrue(pathLengths.size >= 2)
            assertTrue(pathLengths.all { it > 1024 }, "Exercise the actual compiler path beyond the legacy explicit-key bound")
            val ready = ImageCommands(); scene.draw(GraphicsCanvas(ready, images::resolve))
            assertEquals(2, backend.opens); assertEquals(2, ready.pixels.size)
            val ids = ready.pixels.associate { it.rgba[0].toInt() to it.source }
            assertEquals(setOf(10, 90), ids.keys); assertEquals(2, ids.values.toSet().size)
            firstVisible.value = false
            scene.prepare(100f, 100f); runCurrent(); scene.prepare(100f, 100f)
            assertNull(images.resolve(checkNotNull(ids[10])))
            assertNotNull(images.resolve(checkNotNull(ids[90])))
            assertEquals(2, backend.opens); assertEquals(1, backend.closes)
            val retained = ImageCommands(); scene.draw(GraphicsCanvas(retained, images::resolve))
            assertEquals(ids[90], retained.pixels.single().source)
        } finally { scene.closeAndJoin(); images.closeAndJoin() }
        assertEquals(2, backend.closes); assertEquals(1, backend.closed)
    }

    @Test fun ordinaryImageCallSitesKeepIndependentResourcesAndDisposeOnlyTheRemovedCall() = runTest {
        val lifecycle = Lifecycle(LifecycleState.Started)
        val backend = FakeImageBackend(false)
        val images = ImageUiOwner(this, lifecycle, backend, smallLimits, 2, ManualImageClock())
        val scene = UiScene(UiTextMeasurer { text, _ -> text.length * 8f })
        scene.attachOwner(UiCompositionOwner(lifecycle, coroutineContext + images))
        val firstVisible = mutableStateOf(true)
        try {
            scene.setComposableContent {
                if (firstVisible.value) ExtractedImage(AssetSource.File("first"))
                ExtractedImage(AssetSource.File("second"))
            }
            scene.prepare(100f, 100f); runCurrent(); scene.prepare(100f, 100f)
            val initial = ImageCommands(); scene.draw(GraphicsCanvas(initial, images::resolve))
            assertEquals(2, backend.opens)
            assertEquals(2, initial.pixels.size)
            val byRed = initial.pixels.associate { it.rgba[0].toInt() to it.source }
            assertEquals(setOf(10, 90), byRed.keys)
            assertEquals(2, byRed.values.toSet().size, "Compiler call groups must isolate the internal constant key")
            firstVisible.value = false
            scene.prepare(100f, 100f); runCurrent(); scene.prepare(100f, 100f)
            assertNull(images.resolve(checkNotNull(byRed[10])))
            assertNotNull(images.resolve(checkNotNull(byRed[90])))
            assertEquals(2, backend.opens); assertEquals(1, backend.closes)
            val retained = ImageCommands(); scene.draw(GraphicsCanvas(retained, images::resolve))
            assertEquals(byRed[90], retained.pixels.single().source)
        } finally { scene.closeAndJoin(); images.closeAndJoin() }
        assertEquals(2, backend.closes)
        assertEquals(1, backend.closed)
    }

    @Test fun ordinaryLoadingAndErrorSlotsRunInTheActualWidgetChildScope() = runTest {
        val lifecycle = Lifecycle(LifecycleState.Started)
        val release = CompletableDeferred<Unit>()
        val backend = FakeImageBackend(false).also { it.opening = { release.await(); error("controlled decode failure") } }
        val images = ImageUiOwner(this, lifecycle, backend, smallLimits, 1, ManualImageClock())
        val scene = UiScene(UiTextMeasurer { text, _ -> text.length * 8f })
        scene.attachOwner(UiCompositionOwner(lifecycle, coroutineContext + images))
        val source = AssetSource.Bytes(byteArrayOf(1))
        try {
            scene.setComposableContent { ExtractedImageSlots(source) }
            scene.prepare(100f, 100f); runCurrent(); scene.prepare(100f, 100f)
            assertNotNull(scene.bounds("loading")); assertNull(scene.bounds("failure"))
            release.complete(Unit); runCurrent(); scene.prepare(100f, 100f)
            assertNull(scene.bounds("loading")); assertNotNull(scene.bounds("failure"))
            assertEquals(1, backend.opens); assertEquals(1, backend.closes)
        } finally { release.complete(Unit); scene.closeAndJoin(); images.closeAndJoin() }
    }
}
