@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.platform.browser

import com.mcal.ui.geometry.UiRect
import com.mcal.ui.input.*
import com.mcal.ui.text.TextRange
import kotlinx.browser.document
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.js.*
import kotlin.test.*

private external interface ClipboardFixture : JsAny { val copied: String?; fun restore() }
private fun clipboardFixture(reject: Boolean, asynchronous: Boolean): ClipboardFixture = js("""{
    const descriptor=Object.getOwnPropertyDescriptor(navigator,'clipboard'),original=document.execCommand;
    let copied=null;
    Object.defineProperty(navigator,'clipboard',{configurable:true,value:asynchronous?{
        writeText(text){copied=text;return reject?Promise.reject(new DOMException('Denied','NotAllowedError')):Promise.resolve();}
    }:null});
    document.execCommand=function(command){
        if(command!=='copy')throw new Error('Unexpected clipboard command');
        copied=document.activeElement.value.slice(document.activeElement.selectionStart,document.activeElement.selectionEnd);
        return !reject;
    };
    return {get copied(){return copied;},restore(){document.execCommand=original;
        if(descriptor)Object.defineProperty(navigator,'clipboard',descriptor);else delete navigator.clipboard;}};
}""")
class BrowserClipboardTest {
    @Test fun fallbackCopiesTheRequestedTextAndPreservesEditingSelection() = runTest {
        verifyCopy(reject = false, asynchronous = false)
    }
    @Test fun fallbackDenialStillRestoresFocusAndRemovesItsTemporaryEditor() = runTest {
        verifyCopy(reject = true, asynchronous = false)
    }
    @Test fun asynchronousWriteReportsItsPermissionResult() = runTest {
        verifyCopy(reject = false, asynchronous = true)
        verifyCopy(reject = true, asynchronous = true)
    }
    private suspend fun verifyCopy(reject: Boolean, asynchronous: Boolean) {
        val root = document.createElement("div"); root.id = "nativekit-clipboard-test"
        document.body!!.appendChild(root)
        val clipboard = clipboardFixture(reject, asynchronous)
        val input = BrowserTextInput(root.id) {}
        var edits = 0
        try {
            input.open("field", "old selection", UiRect(0f, 0f, 200f, 60f))
            input.updateEditingState("field", UiTextEditingState("old selection", TextRange(1, 4), 1, 0), {}, { _: UiTextEdit -> edits++ })
            input.requestKeyboard()
            val editor = document.activeElement
            val completed = CompletableDeferred<Boolean>()
            input.copyText("new 😀 text") { completed.complete(it) }
            assertEquals(!reject, completed.await())
            assertEquals("new 😀 text", clipboard.copied)
            assertEquals(if (reject) null else "new 😀 text", input.clipboard())
            assertSame(editor, document.activeElement)
            assertEquals(1, root.querySelectorAll("textarea").length)
            assertEquals("old selection", currentEditorValue(root.id))
            assertEquals("1:4", currentEditorSelection(root.id))
            assertEquals(0, edits)
        } finally { input.dispose(); clipboard.restore(); root.remove() }
    }
}
private fun currentEditorValue(root: String): String = js("document.getElementById(root).querySelector('textarea').value")
private fun currentEditorSelection(root: String): String = js("{const area=document.getElementById(root).querySelector('textarea');return area.selectionStart+':'+area.selectionEnd;}")
