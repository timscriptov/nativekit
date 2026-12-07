package com.mcal.ui

import com.mcal.ui.geometry.UiRect
import com.mcal.ui.input.*
import com.mcal.ui.platform.testTag
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.*
import kotlin.test.*

private class DeferredClipboard : UiTextInput {
    var copy: ((Boolean) -> Unit)? = null
    var paste: ((String) -> Unit)? = null
    override fun open(key: String, text: String, bounds: UiRect) {}
    override fun canPaste() = true
    override fun copyText(text: String, onComplete: (Boolean) -> Unit) { copy = onComplete }
    override fun paste(onText: (String) -> Unit): Boolean { paste = onText; return true }
    override fun close() {}
}
class AsyncClipboardTest {
    @Test fun anUnavailableClipboardCannotMakeCutDiscardText() {
        val clipboard = object : UiTextInput {
            override fun open(key: String, text: String, bounds: UiRect) {}
            override fun close() {}
        }
        val value = mutableStateOf("keep this")
        val scene = UiScene(UiTextMeasurer { text, _ -> text.length * 10f }, clipboard)
        scene.setContent { TextField(value.value, { value.value = it }, Modifier.width(240f).height(60f).testTag("field")) }
        scene.prepare(300f, 100f); scene.focus("field"); scene.selectText(0, value.value.length)
        assertTrue(scene.performTextAction(UiTextAction.Cut))
        assertEquals("keep this", value.value)
        var copied: Boolean? = null
        clipboard.copyText("value") { copied = it }
        assertEquals(false, copied)
    }

    @Test fun deniedCutRetainsTextAndLatePasteCannotEditAnotherSession() {
        val clipboard = DeferredClipboard(); val value = mutableStateOf("hello")
        val scene = UiScene(UiTextMeasurer { text, _ -> text.length * 10f }, clipboard)
        scene.setContent { Column {
            TextField(value.value, { value.value = it }, Modifier.width(200f).height(60f).testTag("first"))
            TextField("other", {}, Modifier.width(200f).height(60f).testTag("second"))
        } }
        scene.prepare(300f, 200f); scene.focus("first"); scene.selectText(0, 5)
        assertTrue(scene.performTextAction(UiTextAction.Cut))
        clipboard.copy!!(false); assertEquals("hello", value.value)
        assertTrue(scene.performTextAction(UiTextAction.Paste)); val stale = clipboard.paste!!
        scene.focus("second"); stale("stale")
        assertEquals("hello", value.value)
        scene.focus("first"); scene.selectText(0, 5)
        scene.performTextAction(UiTextAction.Cut); clipboard.copy!!(true)
        assertEquals("", value.value)
    }
}
