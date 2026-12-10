package com.mcal.ui

import com.mcal.lifecycle.Lifecycle
import com.mcal.lifecycle.LifecycleState
import com.mcal.savedstate.SavedStateRegistry
import com.mcal.ui.geometry.UiRect
import com.mcal.ui.lazy.LazyListState
import com.mcal.ui.platform.testTag
import com.mcal.ui.render.UiCanvas
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.*
import com.mcal.ui.theme.UiTextStyle
import com.mcal.ui.widget.UiImage
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.builtins.serializer
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class CompositionOwnershipTest {
    private fun scene() = UiScene(UiTextMeasurer { text, _ -> text.length * 8f })

    @Test fun ordinaryContainersRecomposeOnlyTheGroupThatReadTheChangedState() {
        val first = mutableStateOf(0)
        val second = mutableStateOf(0)
        val scene = scene()
        var rootCalls = 0
        var firstCalls = 0
        var secondCalls = 0
        scene.setContent {
            rootCalls++
            Column("first", Modifier.width(120f).height(60f)) { firstCalls++; Text("first ${first.value}") }
            Column("second", Modifier.width(120f).height(60f)) { secondCalls++; Text("second ${second.value}") }
        }
        scene.prepare(300f, 200f)
        val rootCompositions = scene.compositionCount
        val canvas = OwnershipCanvas()
        scene.draw(canvas)
        first.value++
        scene.prepare(300f, 200f)
        assertEquals(1, rootCalls)
        assertEquals(2, firstCalls)
        assertEquals(1, secondCalls)
        assertEquals(rootCompositions, scene.compositionCount)
        scene.draw(canvas)
        assertTrue("first 1" in canvas.texts)
        val layouts = scene.layoutCount
        val subtrees = scene.subtreeCompositionCount
        val draws = scene.drawCount
        scene.invalidateDraw()
        scene.draw(canvas)
        assertEquals(layouts, scene.layoutCount)
        assertEquals(subtrees, scene.subtreeCompositionCount)
        assertEquals(draws + 1, scene.drawCount)
    }

    @Test fun drawReadsInvalidateDrawingWithoutCompositionOrLayout() {
        val color = mutableStateOf(1)
        val scene = scene()
        var compositions = 0
        scene.setContent {
            compositions++
            Canvas(Modifier.width(20f).height(20f)) { color.value }
        }
        val canvas = OwnershipCanvas()
        scene.prepare(100f, 100f)
        scene.draw(canvas)
        assertFalse(scene.needsDraw)
        val layouts = scene.layoutCount
        color.value = 2
        assertTrue(scene.needsDraw)
        scene.draw(canvas)
        assertEquals(1, compositions)
        assertEquals(layouts, scene.layoutCount)
        assertFalse(scene.needsDraw)
        scene.close()
        color.value = 3
        assertFalse(scene.needsDraw)
    }

    @Test fun conditionalAndChangedEffectsDisposeOnceAfterSuccessfulComposition() {
        val visible = mutableStateOf(true)
        val identity = mutableStateOf(0)
        val events = mutableListOf<String>()
        val scene = scene()
        scene.setContent {
            Column("effects") {
                if (visible.value) {
                    val id = identity.value
                    DisposableEffect("resource", id) {
                        events += "start:$id"
                        AutoCloseable { events += "close:$id" }
                    }
                }
            }
        }
        scene.prepare(100f, 100f)
        identity.value = 1
        scene.prepare(100f, 100f)
        visible.value = false
        scene.prepare(100f, 100f)
        scene.close(); scene.close()
        assertEquals(listOf("start:0", "close:0", "start:1", "close:1"), events)
    }

    @Test fun nestedConditionalRemovalDisposesResourcesAddedByAPartialRecomposition() {
        val parent = mutableStateOf(true)
        val child = mutableStateOf(false)
        var disposed = 0
        val scene = scene()
        scene.setContent {
            Column("parent") {
                if (parent.value) Column("child") {
                    if (child.value) DisposableEffect("resource") { AutoCloseable { disposed++ } }
                }
            }
        }
        scene.prepare(100f, 100f)
        child.value = true
        scene.prepare(100f, 100f)
        parent.value = false
        scene.prepare(100f, 100f)
        assertEquals(1, disposed)
    }

    @Test fun failedCompositionNeverStartsItsEffectsAndCanBeRetried() {
        val fail = mutableStateOf(true)
        val scene = scene()
        var starts = 0
        scene.setContent {
            DisposableEffect("resource") { starts++; AutoCloseable {} }
            if (fail.value) error("retry")
        }
        assertFailsWith<IllegalStateException> { scene.prepare(100f, 100f) }
        assertEquals(0, starts)
        fail.value = false
        scene.prepare(100f, 100f)
        assertEquals(1, starts)
        scene.close()
    }

    @Test fun aModalAddedByPartialRecompositionJoinsTheRootAndRestoresFocus() {
        val expanded = mutableStateOf(false)
        val scene = scene()
        scene.setContent {
            Column("content") {
                TextButton({}, Modifier.width(80f).height(32f).testTag("trigger")) { Text("Open") }
                if (expanded.value) BottomSheet({}, 100f) {
                    TextButton({}, Modifier.width(80f).height(32f).testTag("option")) { Text("Option") }
                }
            }
        }
        scene.prepare(300f, 200f)
        scene.focus("trigger", reveal = false)
        expanded.value = true
        scene.prepare(300f, 200f)
        assertNotNull(scene.bounds("option"))
        expanded.value = false
        scene.prepare(300f, 200f)
        assertNull(scene.bounds("option"))
        assertEquals("trigger", scene.focusedKey)
        scene.close()
    }

    @Test fun destroyedOwnerCancelsQueuedEffectsAndDetachesCallbacks() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val lifecycle = Lifecycle(LifecycleState.Started)
        val registry = SavedStateRegistry()
        val owner = UiCompositionOwner(lifecycle, dispatcher, registry)
        val scene = scene()
        scene.attachOwner(owner)
        var started = 0
        var disposed = 0
        val state = mutableStateOf(0)
        scene.setContent {
            Text("${state.value}")
            DisposableEffect("resource") { AutoCloseable { disposed++ } }
            LaunchedEffect("queued") { started++; awaitCancellation() }
        }
        scene.prepare(100f, 100f)
        lifecycle.moveTo(LifecycleState.Destroyed)
        state.value++
        runCurrent()
        scene.closeAndJoin()
        assertEquals(0, started)
        assertEquals(1, disposed)
        assertTrue(owner.isClosed)
        assertFalse(scene.needsAnimationFrame)
        assertTrue(registry.save().isEmpty())
    }

    @Test fun joinedCloseWaitsForFinalizersAndLifecycleRestartWaitsForCancellation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val lifecycle = Lifecycle(LifecycleState.Started)
        val owner = UiCompositionOwner(lifecycle, dispatcher)
        val scene = scene()
        scene.attachOwner(owner)
        val events = mutableListOf<String>()
        scene.setContent {
            LaunchedEffect("job") {
                events += "start"
                try { awaitCancellation() } finally {
                    withContext(NonCancellable) { delay(10); events += "finish" }
                }
            }
        }
        scene.prepare(100f, 100f)
        runCurrent()
        lifecycle.moveTo(LifecycleState.Created)
        lifecycle.moveTo(LifecycleState.Started)
        runCurrent()
        assertEquals(listOf("start"), events)
        advanceTimeBy(10); runCurrent()
        assertEquals(listOf("start", "finish", "start"), events)
        val closed = async { scene.closeAndJoin() }
        runCurrent()
        assertFalse(closed.isCompleted)
        advanceUntilIdle()
        closed.await()
        assertEquals(listOf("start", "finish", "start", "finish"), events)
    }

    @Test fun keyedStateFocusAndScrollSurviveReorderAndRegistryRecreation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val order = mutableStateOf(listOf("a", "b"))
        val states = mutableMapOf<String, UiState<Int>>()
        val registry = SavedStateRegistry()
        fun make(registry: SavedStateRegistry): UiScene = scene().also { scene ->
            scene.attachOwner(UiCompositionOwner(Lifecycle(LifecycleState.Started), dispatcher, registry))
            scene.setContent {
                for (id in order.value) key(id) {
                    states[id] = rememberSaveable("count", uiSaver(Int.serializer())) { 0 }
                    TextButton({}, Modifier.width(80f).height(32f).testTag("button:$id")) { Text(id) }
                }
                ScrollColumn("scroll", Modifier.width(100f).height(80f), gap = 0f) {
                    repeat(10) { Text("row:$it", Modifier.height(30f).testTag("row:$it")) }
                }
            }
            scene.prepare(300f, 200f)
        }
        val first = make(registry)
        states.getValue("a").value = 7
        first.focus("button:a", reveal = false)
        first.scrollAt(50f, 40f, 0f, 45f, precise = true)
        first.prepare(300f, 200f)
        val offset = assertNotNull(first.bounds("row:0")).y
        order.value = listOf("b", "a")
        first.prepare(300f, 200f)
        assertEquals(7, states.getValue("a").value)
        assertEquals("button:a", first.focusedKey)
        assertEquals(offset, assertNotNull(first.bounds("row:0")).y)
        val encoded = registry.encode()
        first.closeAndJoin()
        val restored = make(SavedStateRegistry.decode(encoded))
        assertEquals(7, states.getValue("a").value)
        assertEquals(0, states.getValue("b").value)
        assertEquals("button:a", restored.focusedKey)
        assertEquals(offset, assertNotNull(restored.bounds("row:0")).y)
        restored.closeAndJoin()
    }

    @Test fun keyedLazyRowsRestoreTheirStateAndAnchorAfterReorderedRecreation() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val ids = mutableStateOf((0 until 60).map { "row:$it" })
        val states = mutableMapOf<String, UiState<Int>>()
        var list: LazyListState? = null
        fun make(registry: SavedStateRegistry): UiScene = scene().also { scene ->
            scene.attachOwner(UiCompositionOwner(Lifecycle(LifecycleState.Started), dispatcher, registry))
            scene.setContent {
                val state = rememberLazyListState("timeline")
                list = state
                val rows = ids.value
                LazyColumn(Modifier.width(120f).height(100f).testTag("timeline"), state = state) {
                    items(rows, key = { it }) { id ->
                        states[id] = rememberSaveable("count", uiSaver(Int.serializer())) { 0 }
                        Text(id, Modifier.height(30f))
                    }
                }
            }
            scene.prepare(300f, 200f)
        }
        val registry = SavedStateRegistry()
        val first = make(registry)
        list!!.scrollToItem(30, 4f)
        first.prepare(300f, 200f)
        val anchor = list!!.firstVisibleItemKey
        states.getValue("row:30").value = 9
        val offset = list!!.firstVisibleItemScrollOffset
        val saved = registry.encode()
        first.closeAndJoin()
        ids.value = listOf("new") + ids.value
        val second = make(SavedStateRegistry.decode(saved))
        assertEquals(anchor, list!!.firstVisibleItemKey)
        assertEquals(offset, list!!.firstVisibleItemScrollOffset)
        assertEquals(9, states.getValue("row:30").value)
        second.closeAndJoin()
    }

    @Test fun lazyListAnchorIsSavedByTheCompositionOwner() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val registry = SavedStateRegistry()
        var list: LazyListState? = null
        fun make(registry: SavedStateRegistry): UiScene = scene().also { scene ->
            scene.attachOwner(UiCompositionOwner(Lifecycle(LifecycleState.Started), dispatcher, registry))
            scene.setContent {
                val state = rememberLazyListState("timeline")
                list = state
                LazyColumn(Modifier.width(120f).height(100f), state = state) {
                    items(100) { Text("item:$it", Modifier.height(30f)) }
                }
            }
            scene.prepare(300f, 200f)
        }
        val first = make(registry)
        list!!.scrollToItem(40, 4f)
        first.prepare(300f, 200f)
        val index = list!!.firstVisibleItemIndex
        val offset = list!!.firstVisibleItemScrollOffset
        val saved = registry.encode()
        first.closeAndJoin()
        val second = make(SavedStateRegistry.decode(saved))
        assertEquals(index, list!!.firstVisibleItemIndex)
        assertEquals(offset, list!!.firstVisibleItemScrollOffset)
        second.closeAndJoin()
    }
}

private class OwnershipCanvas : UiCanvas {
    val texts = mutableListOf<String>()
    override fun pushClip(rect: UiRect) {}
    override fun popClip() {}
    override fun roundRect(rect: UiRect, radius: Float, color: Int) {}
    override fun strokeRoundRect(rect: UiRect, radius: Float, width: Float, color: Int) {}
    override fun line(x1: Float, y1: Float, x2: Float, y2: Float, width: Float, color: Int) {}
    override fun glassRect(rect: UiRect, radius: Float, tint: Int) {}
    override fun image(image: UiImage, rect: UiRect, tint: Int) {}
    override fun image(image: UiImage, rect: UiRect, tint: Int, source: UiRect, cornerRadius: Float) {}
    override fun text(text: String, x: Float, y: Float, style: UiTextStyle, color: Int) { texts += text }
}
