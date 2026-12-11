@file:OptIn(com.mcal.ui.InternalUiApi::class)

package com.mcal.devtools

import com.mcal.ui.Modifier
import com.mcal.ui.platform.testTag
import com.mcal.ui.runtime.UiDiagnosticReason
import com.mcal.ui.runtime.mutableStateOf
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class PreviewHarnessTest {
    @Test fun inspectorAndInputUseRealSceneAndBoundedEvents() = runTest {
        val label = mutableStateOf("before")
        val preview = PreviewHarness.createWithScope(this, 240f, 120f) {
            Button({ label.value = "after" }, Modifier.width(160f).height(48f).testTag("button")) { Text(label.value) }
        }
        val inspector = SceneInspector(preview.scene, eventLimit = 2)
        try {
            assertEquals(IdleResult.Idle, preview.awaitIdle())
            val before = inspector.snapshot()
            assertTrue(before.tree.nodes.any { it.key == "button" && it.type == "Button" })
            assertTrue(preview.click("button"))
            assertEquals(IdleResult.Idle, preview.awaitIdle())
            assertEquals("after", label.value)
            inspector.select("button"); assertNotNull(inspector.selectedBounds())
            val after = inspector.snapshot()
            assertTrue(after.events.size <= 2)
            assertTrue(after.events.any { it.reason == UiDiagnosticReason.Input || it.reason == UiDiagnosticReason.State })
            assertTrue(preview.canvas.snapshot().isNotEmpty())
        } finally { inspector.close(); preview.closeAndJoin() }
    }
    @Test fun boundedIdleDistinguishesContinuousAnimation() = runTest {
        val preview = PreviewHarness.createWithScope(this, 240f, 120f) { Skeleton(Modifier.width(180f).height(48f)) }
        try {
            assertEquals(IdleResult.AnimationActive, preview.awaitIdle(maximumFrames = 3))
            preview.scene.theme = preview.scene.theme.copy(motionEnabled = false)
            assertEquals(IdleResult.Idle, preview.awaitIdle(maximumFrames = 3))
        } finally { preview.closeAndJoin() }
    }
    @Test fun closeDestroysLifecycleAndRejectsLateInput() = runTest {
        val preview = PreviewHarness.createWithScope(this, 100f, 100f) { Text("sample") }
        preview.closeAndJoin(); preview.closeAndJoin()
        assertEquals(com.mcal.lifecycle.LifecycleState.Destroyed, preview.lifecycle.state.value)
        assertFailsWith<IllegalStateException> { preview.frame() }
    }
}
