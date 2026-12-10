package com.mcal.ui

import com.mcal.ui.platform.testTag
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.*
import kotlin.test.*

class UiDiagnosticsTest {
    @Test fun boundedTreeAndQueuedObserverContainNoUserText() {
        val scene = UiScene(UiTextMeasurer { text, _ -> text.length * 8f })
        val events = mutableListOf<UiDiagnosticEvent>()
        val observation = scene.observeDiagnostics { events.add(it) }
        scene.setContent { Column { Text("private content", Modifier.testTag("content")) } }
        scene.prepare(200f, 100f)
        val tree = scene.diagnosticTree()
        assertTrue(tree.nodes.any { it.key == "content" && it.parentKey != null })
        assertFalse(tree.toString().contains("private content"))
        assertTrue(scene.diagnosticTree(1).truncated)
        assertTrue(events.isEmpty())
        repeat(600) { scene.invalidateDraw() }
        assertTrue(scene.droppedDiagnosticEvents > 0)
        assertTrue(scene.drainDiagnostics() <= 512)
        assertTrue(events.any { it.reason == UiDiagnosticReason.Draw })
        observation.close(); val count = events.size
        scene.invalidateDraw(); scene.drainDiagnostics(); assertEquals(count, events.size)
        scene.close()
    }
}
