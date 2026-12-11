@file:OptIn(com.mcal.ui.InternalUiApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.mcal.devtools

import com.mcal.lifecycle.LifecycleState
import com.mcal.ui.Button
import com.mcal.ui.Modifier
import com.mcal.ui.Text
import com.mcal.ui.platform.testTag
import com.mcal.ui.runtime.Composable
import com.mcal.ui.runtime.DisposableEffect
import com.mcal.ui.runtime.LaunchedEffect
import com.mcal.ui.runtime.getValue
import com.mcal.ui.runtime.mutableStateOf
import com.mcal.ui.runtime.remember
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

class ComposableDevtoolsTest {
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
