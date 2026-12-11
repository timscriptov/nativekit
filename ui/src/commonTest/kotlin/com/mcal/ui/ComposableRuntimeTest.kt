@file:OptIn(com.mcal.ui.InternalUiApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.mcal.ui

import com.mcal.lifecycle.Lifecycle
import com.mcal.lifecycle.LifecycleState
import com.mcal.ui.geometry.UiRect
import com.mcal.ui.platform.testTag
import com.mcal.ui.render.UiCanvas
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.Composable
import com.mcal.ui.runtime.DisposableEffect
import com.mcal.ui.runtime.LaunchedEffect
import com.mcal.ui.runtime.MutableState
import com.mcal.ui.runtime.UiCompositionOwner
import com.mcal.ui.runtime.UiScene
import com.mcal.ui.runtime.getValue
import com.mcal.ui.runtime.internal.CompositionBridge
import com.mcal.ui.runtime.key
import com.mcal.ui.runtime.mutableStateOf
import com.mcal.ui.runtime.remember
import com.mcal.ui.runtime.setValue
import com.mcal.ui.semantics.UiAccessibilityAction
import com.mcal.ui.semantics.UiAccessibilityRequest
import com.mcal.ui.theme.UiTextStyle
import com.mcal.ui.unit.dp
import com.mcal.ui.widget.UiImage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.*

// All application content below is ordinary Kotlin: no UiScope receiver or manual bridge groups.
@Composable
private fun RuntimeCounter(id: String, allocations: MutableList<String>) {
    var count by remember { allocations.add(id); mutableStateOf(0) }
    Button({ count++ }, Modifier.width(120.dp).height(32.dp).testTag("counter:$id")) { Text("$id=$count") }
}

private class RuntimeValue<T>(val value: T)

@Composable
private fun <T> RuntimeRememberedValue(value: T): RuntimeValue<T> = remember { RuntimeValue(value) }

@Composable
private fun <T> RuntimeGenericLabel(value: T, published: (RuntimeValue<T>) -> Unit) {
    val result = RuntimeRememberedValue(value)
    published(result)
    Text(result.value.toString())
}

private data class RuntimeEqualKey(val id: Int)

@Composable
private fun RuntimeKeyedRow(id: RuntimeEqualKey, values: MutableMap<Int, MutableState<Int>>, events: MutableList<String>) {
    val count = remember { mutableStateOf(0) }
    values[id.id] = count
    DisposableEffect(Unit) {
        events.add("start:${id.id}")
        onDispose { events.add("stop:${id.id}") }
    }
    Button({ count.value++ }, Modifier.width(120.dp).height(32.dp).testTag("row:${id.id}")) {
        Text("row${id.id}=${count.value}")
    }
}

@Composable
private fun RuntimeResource(id: Int, events: MutableList<String>) {
    DisposableEffect(id) {
        events.add("start:$id")
        onDispose { events.add("stop:$id") }
    }
    Text("resource:$id")
}

@Composable
private fun RuntimeLaunchedResource(id: Int, release: CompletableDeferred<Unit>, events: MutableList<String>) {
    LaunchedEffect(id) {
        events.add("start:$id")
        try { awaitCancellation() }
        finally {
            events.add("cancel:$id")
            withContext(NonCancellable) { release.await(); events.add("finish:$id") }
        }
    }
    Text("job:$id")
}

@Composable
private fun RuntimeFailedContent(failure: Throwable, events: MutableList<String>) {
    Text("partial", Modifier.testTag("partial"))
    DisposableEffect(Unit) {
        events.add("failed-factory")
        onDispose { events.add("failed-dispose") }
    }
    LaunchedEffect(Unit) { events.add("failed-launch") }
    throw failure
}

@Composable
private fun RuntimeSuccessfulContent(tag: String, events: MutableList<String>) {
    Text(tag, Modifier.testTag(tag))
    DisposableEffect(Unit) {
        events.add("start:$tag")
        onDispose { events.add("stop:$tag") }
    }
}

/** Exercises real scene/compiler/application composition rather than manually constructing its ABI. */
class ComposableRuntimeTest {
    private fun scene() = UiScene(UiTextMeasurer { text, _ -> text.length * 8f })
    private fun activate(scene: UiScene, key: String) {
        assertTrue(scene.performAccessibilityAction(UiAccessibilityRequest(key, UiAccessibilityAction.Activate)))
    }
    private fun texts(scene: UiScene): List<String> = RuntimeCanvas().also { scene.draw(it) }.texts

    @Test fun twoCallSitesOfOneExtractedFunctionRememberIndependentDelegatedState() {
        val scene = scene(); val allocations = mutableListOf<String>()
        try {
            scene.setComposableContent {
                RuntimeCounter("left", allocations)
                RuntimeCounter("right", allocations)
            }
            scene.prepare(240f, 240f)
            assertEquals(listOf("left=0", "right=0"), texts(scene))
            activate(scene, "counter:left"); activate(scene, "counter:left")
            activate(scene, "counter:right")
            scene.prepare(240f, 240f)
            assertEquals(listOf("left=2", "right=1"), texts(scene))
            scene.invalidate(); scene.prepare(240f, 240f)
            assertEquals(listOf("left=2", "right=1"), texts(scene))
            assertEquals(listOf("left", "right"), allocations)
        } finally { scene.close() }
    }

    @Test fun conditionalCallInsertionAndRemovalDoNotShiftAnUnrelatedRememberedState() {
        val scene = scene(); val allocations = mutableListOf<String>()
        var showOptional by mutableStateOf(false)
        try {
            scene.setComposableContent {
                if (showOptional) RuntimeCounter("optional", allocations)
                RuntimeCounter("stable", allocations)
            }
            scene.prepare(240f, 240f)
            activate(scene, "counter:stable"); scene.prepare(240f, 240f)
            showOptional = true; scene.prepare(240f, 240f)
            assertEquals(listOf("optional=0", "stable=1"), texts(scene))
            activate(scene, "counter:optional"); scene.prepare(240f, 240f)
            showOptional = false; scene.prepare(240f, 240f)
            assertEquals(listOf("stable=1"), texts(scene)); assertNull(scene.bounds("counter:optional"))
            showOptional = true; scene.prepare(240f, 240f)
            assertEquals(listOf("optional=0", "stable=1"), texts(scene))
            assertEquals(1, allocations.count { it == "stable" })
            assertEquals(2, allocations.count { it == "optional" })
        } finally { scene.close() }
    }

    @Test fun genericComposableReturnValuesKeepTheirTypeValueAndRememberedIdentity() {
        val scene = scene()
        var stringInput by mutableStateOf("first")
        var stringResult: RuntimeValue<String>? = null
        var intResult: RuntimeValue<Int>? = null
        try {
            scene.setComposableContent {
                RuntimeGenericLabel(stringInput) { stringResult = it }
                RuntimeGenericLabel(42) { intResult = it }
            }
            scene.prepare(240f, 240f)
            val originalString = assertNotNull(stringResult); val originalInt = assertNotNull(intResult)
            assertEquals("first", originalString.value); assertEquals(42, originalInt.value)
            assertEquals(listOf("first", "42"), texts(scene))
            stringInput = "replacement"; scene.prepare(240f, 240f)
            assertSame(originalString, stringResult); assertSame(originalInt, intResult)
            assertEquals(listOf("first", "42"), texts(scene))
        } finally { scene.close() }
    }

    @Test fun equalObjectKeysKeepStateAndUnitEffectsAcrossReorderAndDisposeOnlyRemovedRows() {
        val scene = scene()
        var order by mutableStateOf(listOf(RuntimeEqualKey(1), RuntimeEqualKey(2), RuntimeEqualKey(3)))
        val values = mutableMapOf<Int, MutableState<Int>>(); val events = mutableListOf<String>()
        try {
            scene.setComposableContent {
                for (id in order) key(id) { RuntimeKeyedRow(id, values, events) }
            }
            scene.prepare(240f, 240f)
            val originals = values.toMap()
            assertEquals(listOf("start:1", "start:2", "start:3"), events)
            activate(scene, "row:1"); scene.prepare(240f, 240f)
            order = listOf(RuntimeEqualKey(3), RuntimeEqualKey(1), RuntimeEqualKey(2))
            values.clear(); scene.prepare(240f, 240f)
            originals.forEach { (id, value) -> assertSame(value, values[id]) }
            assertEquals(listOf("row3=0", "row1=1", "row2=0"), texts(scene))
            assertEquals(listOf("start:1", "start:2", "start:3"), events)
            order = listOf(RuntimeEqualKey(3), RuntimeEqualKey(1))
            values.clear(); scene.prepare(240f, 240f)
            assertEquals(setOf(1, 3), values.keys)
            assertSame(originals[1], values[1]); assertSame(originals[3], values[3])
            assertEquals(listOf("row3=0", "row1=1"), texts(scene))
            assertEquals(listOf("start:1", "start:2", "start:3", "stop:2"), events)
        } finally { scene.close(); scene.close() }
        assertEquals(3, events.count { it.startsWith("start:") })
        assertEquals(3, events.count { it.startsWith("stop:") })
        assertEquals(setOf("stop:1", "stop:2", "stop:3"), events.filter { it.startsWith("stop:") }.toSet())
    }

    @Test fun disposableEffectKeysReplaceResourcesAndSceneCloseDisposesExactlyOnce() {
        val scene = scene(); val events = mutableListOf<String>(); var id by mutableStateOf(0)
        try {
            scene.setComposableContent { RuntimeResource(id, events) }
            scene.prepare(240f, 240f)
            scene.invalidate(); scene.prepare(240f, 240f)
            assertEquals(listOf("start:0"), events)
            id = 1; scene.prepare(240f, 240f)
            assertEquals(listOf("start:0", "stop:0", "start:1"), events)
        } finally { scene.close(); scene.close() }
        assertEquals(listOf("start:0", "stop:0", "start:1", "stop:1"), events)
    }

    @Test fun launchedEffectWaitsForOwnerCreationAndDestroyedLifecycleJoinsItsFinalizer() = runTest {
        val lifecycle = Lifecycle(LifecycleState.Initialized)
        val owner = UiCompositionOwner(lifecycle, coroutineContext)
        val scene = scene(); scene.attachOwner(owner)
        val release = CompletableDeferred<Unit>(); val events = mutableListOf<String>()
        try {
            scene.setComposableContent { RuntimeLaunchedResource(0, release, events) }
            scene.prepare(240f, 240f); runCurrent()
            assertTrue(events.isEmpty(), "An uncreated owner must not start composition work")
            lifecycle.moveTo(LifecycleState.Created); runCurrent()
            assertEquals(listOf("start:0"), events)
            lifecycle.moveTo(LifecycleState.Started); lifecycle.moveTo(LifecycleState.Resumed); runCurrent()
            assertEquals(listOf("start:0"), events, "Active state changes must not restart one composition effect")
            lifecycle.moveTo(LifecycleState.Destroyed); runCurrent()
            assertTrue(owner.isClosed); assertEquals(listOf("start:0", "cancel:0"), events)
            val closed = async { scene.closeAndJoin() }; runCurrent()
            assertFalse(closed.isCompleted, "Joined close must await the cancelled effect's cleanup")
            release.complete(Unit); runCurrent(); closed.await()
            assertEquals(listOf("start:0", "cancel:0", "finish:0"), events)
            assertFalse(scene.needsDraw)
        } finally { release.complete(Unit); scene.closeAndJoin() }
    }

    @Test fun launchedEffectKeyReplacementWaitsForOldCleanupAndSceneCloseJoinsTheReplacement() = runTest {
        val owner = UiCompositionOwner(Lifecycle(LifecycleState.Started), coroutineContext)
        val scene = scene(); scene.attachOwner(owner)
        val oldRelease = CompletableDeferred<Unit>(); val newRelease = CompletableDeferred<Unit>()
        val events = mutableListOf<String>(); var id by mutableStateOf(0)
        try {
            scene.setComposableContent { RuntimeLaunchedResource(id, if (id == 0) oldRelease else newRelease, events) }
            scene.prepare(240f, 240f); runCurrent()
            id = 1; scene.prepare(240f, 240f); runCurrent()
            assertEquals(listOf("start:0", "cancel:0"), events)
            oldRelease.complete(Unit); runCurrent()
            assertEquals(listOf("start:0", "cancel:0", "finish:0", "start:1"), events)
            val closed = async { scene.closeAndJoin() }; runCurrent()
            assertFalse(closed.isCompleted)
            assertEquals("cancel:1", events.last())
            newRelease.complete(Unit); runCurrent(); closed.await()
            assertEquals(listOf("start:0", "cancel:0", "finish:0", "start:1", "cancel:1", "finish:1"), events)
            assertTrue(owner.isClosed)
        } finally { oldRelease.complete(Unit); newRelease.complete(Unit); scene.closeAndJoin() }
    }

    @Test fun failedComposableDoesNotCommitPartialNodesOrEffectsAndLeavesTheNextSceneUsable() = runTest {
        val scene = scene(); scene.attachOwner(UiCompositionOwner(Lifecycle(LifecycleState.Started), coroutineContext))
        val next = this@ComposableRuntimeTest.scene(); val events = mutableListOf<String>(); val failure = IllegalStateException("expected composition failure")
        try {
            scene.setComposableContent { RuntimeFailedContent(failure, events) }
            assertSame(failure, assertFailsWith<IllegalStateException> { scene.prepare(240f, 240f) })
            runCurrent()
            assertTrue(events.isEmpty(), "An aborted composition must never invoke its registered effect factories")
            assertNull(scene.bounds("partial"))
            assertFailsWith<IllegalStateException> { CompositionBridge.currentScope() }
            next.setComposableContent { RuntimeSuccessfulContent("independent", events) }
            next.prepare(240f, 240f)
            assertNotNull(next.bounds("independent")); assertNull(next.bounds("partial"))
            scene.setComposableContent { RuntimeSuccessfulContent("retry", events) }
            scene.prepare(240f, 240f); runCurrent()
            assertNotNull(scene.bounds("retry")); assertNull(scene.bounds("partial"))
            assertEquals(listOf("start:independent", "start:retry"), events)
            assertFailsWith<IllegalStateException> { CompositionBridge.currentScope() }
        } finally { scene.closeAndJoin(); next.close() }
        assertEquals(setOf("start:independent", "start:retry", "stop:independent", "stop:retry"), events.toSet())
        assertEquals(4, events.size)
    }
}

private class RuntimeCanvas : UiCanvas {
    val texts = mutableListOf<String>()
    override fun pushClip(rect: UiRect) {}
    override fun popClip() {}
    override fun roundRect(rect: UiRect, radius: Float, color: Int) {}
    override fun strokeRoundRect(rect: UiRect, radius: Float, width: Float, color: Int) {}
    override fun line(x1: Float, y1: Float, x2: Float, y2: Float, width: Float, color: Int) {}
    override fun glassRect(rect: UiRect, radius: Float, tint: Int) {}
    override fun image(image: UiImage, rect: UiRect, tint: Int) {}
    override fun image(image: UiImage, rect: UiRect, tint: Int, source: UiRect, cornerRadius: Float) {}
    override fun text(text: String, x: Float, y: Float, style: UiTextStyle, color: Int) { texts.add(text) }
}
