@file:OptIn(com.mcal.ui.InternalUiApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.mcal.devtools

import com.mcal.lifecycle.LifecycleState
import com.mcal.ui.Button
import com.mcal.ui.Box
import com.mcal.ui.Modifier
import com.mcal.ui.Scaffold
import com.mcal.ui.input.UiInputMode
import com.mcal.ui.Text
import com.mcal.ui.platform.testTag
import com.mcal.ui.runtime.Composable
import com.mcal.ui.runtime.DisposableEffect
import com.mcal.ui.runtime.LaunchedEffect
import com.mcal.ui.runtime.getValue
import com.mcal.ui.runtime.mutableStateOf
import com.mcal.ui.runtime.remember
import com.mcal.ui.runtime.rememberSaveable
import com.mcal.ui.runtime.uiSaver
import com.mcal.ui.runtime.setValue
import com.mcal.ui.semantics.UiAccessibilityAction
import com.mcal.ui.semantics.UiAccessibilityRequest
import com.mcal.ui.semantics.UiSemantics
import com.mcal.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.serializer
import kotlin.test.*

@Composable
private fun PreviewOrdinaryCounter(events: MutableList<String>, release: CompletableDeferred<Unit>) {
    var count by remember { mutableStateOf(0) }
    DisposableEffect(Unit) {
        events.add("attach")
        onDispose { events.add("dispose") }
    }
    LaunchedEffect(Unit) {
        events.add("start")
        try { awaitCancellation() }
        finally { withContext(NonCancellable) { release.await(); events.add("finish") } }
    }
    Button({ count++ }, Modifier.width(160.dp).height(48.dp).testTag("counter")) { Text("Count $count") }
}

@Composable
private fun PreviewInspector(snapshot: InspectorSnapshot, onSelect: (String) -> Unit) {
    InspectorPanel(snapshot, onSelect, maximumRows = 2)
}

@Composable
private fun SaveableCounter() {
    var count by rememberSaveable("count", uiSaver(Int.serializer())) { 0 }
    Button({ count++ }, Modifier.width(160.dp).height(48.dp).testTag("saveable-counter")) {
        Text("Saved count $count")
    }
}

class ComposableDevtoolsTest {
    @Test fun saveableCounterRestoresAcrossPreviewRecreation() = runTest {
        val content: @Composable () -> Unit = { SaveableCounter() }
        val original = PreviewHarness.create(this, 240f, 160f, content = content)
        val snapshot = try {
            original.frame()
            assertTrue(original.click("saveable-counter"))
            original.frame()
            original.saveState()
        } finally { original.closeAndJoin() }

        val restored = PreviewHarness.createRestored(this, 240f, 160f, snapshot, content = content)
        try {
            restored.frame()
            assertEquals(listOf("Saved count 1"), restored.canvas.snapshot().filterIsInstance<PreviewCommand.Text>().map { it.text })
            assertTrue(restored.click("saveable-counter"))
            restored.frame()
            assertEquals(listOf("Saved count 2"), restored.canvas.snapshot().filterIsInstance<PreviewCommand.Text>().map { it.text })
        } finally { restored.closeAndJoin() }
    }

    @Test fun paddingBeforeClickableExcludesThePaddingFromPointerHits() = runTest {
        var clicks = 0
        val onClick: () -> Unit = { clicks++ }
        val outer = Modifier.width(80.dp).height(80.dp)
        for (paddingFirst in listOf(true, false)) {
            val modifier = if (paddingFirst) outer.padding(12.dp).clickable(onClick)
                else outer.clickable(onClick).padding(12.dp)
            val preview = PreviewHarness.create(this, 160f, 160f) {
                Box(modifier) { Text("Target") }
            }
            try {
                preview.frame()
                assertEquals(!paddingFirst, preview.scene.pointerDown(1, 4f, 4f, UiInputMode.Touch))
                if (!paddingFirst) assertTrue(preview.scene.pointerUp(1, 4f, 4f))
                assertTrue(preview.scene.pointerDown(2, 20f, 20f, UiInputMode.Touch))
                assertTrue(preview.scene.pointerUp(2, 20f, 20f))
            } finally { preview.closeAndJoin() }
        }
        assertEquals(3, clicks)
    }

    @Test fun scaffoldSeparatesBarsFromItsBody() = runTest {
        val preview = PreviewHarness.create(this, 240f, 160f) {
            Scaffold(
                topBar = { Button({}, Modifier.height(32.dp).testTag("top")) { Text("Top") } },
                bottomBar = { Button({}, Modifier.height(32.dp).testTag("bottom")) { Text("Bottom") } },
            ) {
                Button({}, Modifier.height(48.dp).testTag("body")) { Text("Body") }
            }
        }
        try {
            preview.frame()
            val nodes = preview.semantics().associateBy { it.key }
            val top = nodes.getValue("top").bounds
            val body = nodes.getValue("body").bounds
            val bottom = nodes.getValue("bottom").bounds
            assertEquals(0f, top.y)
            assertTrue(top.y + top.height <= body.y)
            assertTrue(body.y + body.height <= bottom.y)
            assertEquals(160f, bottom.y + bottom.height)
        } finally { preview.closeAndJoin() }
    }

    @Test fun ordinaryPreviewContentHandlesInputKeepsStateAndJoinsItsEffectsOnClose() = runTest {
        val events = mutableListOf<String>(); val release = CompletableDeferred<Unit>()
        val preview = PreviewHarness.create(this, 240f, 160f) { PreviewOrdinaryCounter(events, release) }
        try {
            preview.frame(); runCurrent()
            assertEquals(listOf("attach", "start"), events)
            assertEquals(listOf("Count 0"), preview.canvas.snapshot().filterIsInstance<PreviewCommand.Text>().map { it.text })
            assertTrue(preview.click("counter")); preview.frame()
            assertEquals(listOf("Count 1"), preview.canvas.snapshot().filterIsInstance<PreviewCommand.Text>().map { it.text })
            preview.frame()
            assertEquals(listOf("Count 1"), preview.canvas.snapshot().filterIsInstance<PreviewCommand.Text>().map { it.text })
            assertEquals(listOf("attach", "start"), events, "Ordinary recomposition must retain one effect attachment")
            val closing = async { preview.closeAndJoin() }; runCurrent()
            assertFalse(closing.isCompleted, "Preview close must join the composition coroutine finalizer")
            assertEquals(1, events.count { it == "dispose" })
            release.complete(Unit); runCurrent(); closing.await(); preview.closeAndJoin()
            assertEquals(LifecycleState.Destroyed, preview.lifecycle.state.value)
            assertEquals(1, events.count { it == "finish" })
            assertEquals(1, events.count { it == "dispose" })
        } finally { release.complete(Unit); preview.closeAndJoin() }
    }

    @Test fun twoOrdinaryInspectorPanelsRouteIndependentActionsUsingARealCapturedSnapshot() = runTest {
        val source = PreviewHarness.create(this, 240f, 120f) {
            Button({}, Modifier.width(160.dp).height(48.dp)) { Text("Source widget") }
        }
        val inspector = SceneInspector(source.scene)
        var panels: PreviewHarness? = null
        try {
            source.frame()
            val snapshot = inspector.snapshot()
            assertTrue(snapshot.tree.nodes.size > 2)
            val expected = snapshot.tree.nodes.first().key
            val left = mutableListOf<String>(); val right = mutableListOf<String>()
            val preview = PreviewHarness.create(this, 800f, 700f) {
                PreviewInspector(snapshot) { left.add(it) }
                PreviewInspector(snapshot) { right.add(it) }
            }
            panels = preview; preview.frame()
            val buttons = preview.semantics().filter { it.role == UiSemantics.Role.Button }
            assertEquals(4, buttons.size)
            assertEquals(4, buttons.map { it.key }.toSet().size, "Internal row keys must include the panel's composition scope")
            assertTrue(preview.canvas.snapshot().filterIsInstance<PreviewCommand.Text>().any { it.text == "More nodes omitted" })
            assertTrue(preview.action(UiAccessibilityRequest(buttons[0].key, UiAccessibilityAction.Activate)))
            assertEquals(listOf(expected), left); assertTrue(right.isEmpty())
            assertTrue(preview.action(UiAccessibilityRequest(buttons[2].key, UiAccessibilityAction.Activate)))
            assertEquals(listOf(expected), left); assertEquals(listOf(expected), right)
        } finally { panels?.closeAndJoin(); inspector.close(); source.closeAndJoin() }
    }
}
