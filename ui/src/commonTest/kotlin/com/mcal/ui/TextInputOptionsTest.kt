package com.mcal.ui

import com.mcal.ui.geometry.UiRect
import com.mcal.ui.input.*
import com.mcal.ui.platform.testTag
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.*
import com.mcal.ui.text.PasswordVisualTransformation
import com.mcal.ui.text.TextRange
import com.mcal.ui.text.VisualTransformation
import kotlin.test.*

private class OptionsInput : UiTextInput {
    lateinit var state: UiTextEditingState
    lateinit var edit: (UiTextEdit) -> Unit
    var options = Triple(false, false, false)
    var pendingPaste: ((String) -> Unit)? = null
    override fun open(key: String, text: String, bounds: UiRect) {}
    override fun open(key: String, text: String, bounds: UiRect, sensitive: Boolean, singleLine: Boolean, readOnly: Boolean) {
        options = Triple(sensitive, singleLine, readOnly)
    }
    override fun updateEditingState(key: String, state: UiTextEditingState, onSubmit: () -> Unit, onEdit: (UiTextEdit) -> Unit) {
        this.state = state; edit = onEdit
    }
    override fun canPaste() = true
    override fun paste(onText: (String) -> Unit): Boolean { pendingPaste = onText; return true }
    override fun close() {}
}

class TextInputOptionsTest {
    @Test fun changingPrivacyAndLineModeReconfiguresTheHostAndRejectsPendingInput() {
        val host = OptionsInput()
        val scene = UiScene(UiTextMeasurer { text, _ -> text.length * 10f }, host)
        val value = mutableStateOf("private")
        val password = mutableStateOf(false)
        val line = mutableStateOf(false)
        scene.setContent {
            TextField(scene.readSnapshot { value.value }, { value.value = it },
                Modifier.width(240f).height(60f).testTag("field"),
                visualTransformation = if (scene.readSnapshot { password.value }) PasswordVisualTransformation() else VisualTransformation.None,
                singleLine = scene.readSnapshot { line.value })
        }
        scene.prepare(300f, 100f); scene.focus("field")
        assertEquals(Triple(false, false, false), host.options)
        scene.performTextAction(UiTextAction.Paste)
        val paste = assertNotNull(host.pendingPaste)
        val oldEpoch = host.state.epoch
        val oldEdit = host.edit
        password.value = true; scene.invalidate(); scene.prepare(300f, 100f)
        assertEquals(Triple(true, false, false), host.options)
        assertTrue(host.state.epoch > oldEpoch)
        oldEdit(UiTextEdit("stale", TextRange(5, 5), oldEpoch, 1))
        paste("stale")
        assertEquals("private", value.value)
        val passwordEpoch = host.state.epoch
        line.value = true; scene.invalidate(); scene.prepare(300f, 100f)
        assertEquals(Triple(true, true, false), host.options)
        assertTrue(host.state.epoch > passwordEpoch)
        host.edit(UiTextEdit("new", TextRange(3, 3), host.state.epoch, 1))
        assertEquals("new", value.value)
    }
}
