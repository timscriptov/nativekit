package com.mcal.ui

import com.mcal.ui.text.UiTextEditor
import com.mcal.ui.text.TextRange
import kotlin.test.*

class EditorGraphemeTest {
    private fun boundaries(value: String): List<Int> = when(value) {
        "a\u0301🇺🇸b" -> listOf(0,2,6,7)
        "a\u0301b" -> listOf(0,2,3)
        else -> (0..value.length).toList()
    }
    @Test fun selectionAndDeletionUseEngineGraphemeStops() {
        val editor = UiTextEditor("a\u0301🇺🇸b", ::boundaries)
        editor.select(1)
        assertEquals(TextRange(0), editor.selection)
        editor.select(6)
        editor.delete(backwards = true)
        assertEquals("a\u0301b", editor.text)
        assertEquals(2, editor.caret)
        editor.delete(backwards = true)
        assertEquals("b", editor.text)
        assertEquals(0, editor.caret)
    }
    @Test fun nativeSnapshotsNormalizeCompositionAndRejectStaleEdits() {
        val editor = UiTextEditor("a\u0301b", ::boundaries)
        assertTrue(editor.acceptNative("a\u0301b", 1, 2, editor.epoch, 1, TextRange(1,2)))
        assertEquals(TextRange(0,2), editor.selection)
        assertEquals(TextRange(0,2), editor.composition)
        assertFalse(editor.acceptNative("stale", 0, 0, editor.epoch, 1))
        editor.select(3)
        assertFalse(editor.acceptNative("stale", 0, 0, editor.epoch-1, 2))
        assertEquals("a\u0301b", editor.text)
    }
}
