@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.platform.browser

import com.mcal.ui.*
import com.mcal.ui.runtime.*
import com.mcal.ui.layout.Arrangement
import com.mcal.ui.unit.dp

import com.mcal.lifecycle.LifecycleState
import com.mcal.platform.*
import com.mcal.rhi.WgpuBackend
import com.mcal.text.*
import com.mcal.ui.Modifier
import com.mcal.ui.geometry.UiRect
import com.mcal.ui.input.UiKey
import com.mcal.ui.platform.testTag
import com.mcal.ui.runtime.mutableStateOf
import com.mcal.ui.semantics.*
import com.mcal.ui.text.PasswordVisualTransformation
import com.mcal.ui.text.TextRange
import com.mcal.ui.text.input.TextFieldValue
import kotlinx.browser.document
import kotlinx.coroutines.test.runTest
import kotlin.js.*
import kotlin.test.*

private class EditingApplication(initial: String, private val editorWidth: Float = 280f) : NativeKitApplication {
    override val identity = ApplicationIdentity("com.nativekit.platform.test", "fixtures")
    val editing = mutableStateOf(TextFieldValue(initial))
    val showEditor = mutableStateOf(true)
    val showApply = mutableStateOf(true)
    val editorPassword = mutableStateOf(false)
    val checked = mutableStateOf(false)
    val level = mutableStateOf(40f)
    var clicks = 0
    var forbiddenEdits = 0
    var closes = 0
    override fun create(window: ApplicationWindow) {
        window.setContent {
            Column(Modifier.fillMaxSize().padding(20f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Browser shaped editor")
                if (showEditor.value) {
                    val modifier = Modifier.width(editorWidth).height(56f).testTag("editor")
                        .semantics { contentDescription = "Document" }
                    if (editorPassword.value) TextField(editing.value.text, { editing.value = TextFieldValue(it) },
                        modifier, visualTransformation = PasswordVisualTransformation())
                    else TextField(editing.value, { editing.value = it }, modifier)
                }
                if (showApply.value) Button(onClick = { clicks++ }, modifier = Modifier.width(160f).height(48f).testTag("apply")) { Text("Apply") }
                Switch(checked = checked.value, onCheckedChange = { checked.value = it }, modifier = Modifier.width(180f).height(48f).testTag("sound").semantics { contentDescription = "Sound" })
                Slider(value = level.value, onValueChange = { level.value = it }, valueRange = 0f..100f, modifier = Modifier.width(240f).height(48f).testTag("level").semantics { contentDescription = "Volume" })
                TextField("Locked", { forbiddenEdits++ }, Modifier.width(240f).height(56f).testTag("locked")
                    .semantics { contentDescription = "Read only" }, readOnly = true)
                TextField("private-value", {}, Modifier.width(240f).height(56f).testTag("secret")
                    .semantics { contentDescription = "Password" }, visualTransformation = PasswordVisualTransformation())
                Button(onClick = { forbiddenEdits++ }, modifier = Modifier.width(160f).height(48f).testTag("blocked"), enabled = false) { Text("Blocked") }
            }
        }
    }
    override fun closed() { closes++ }
}

private suspend fun openEditingHost(root: String, app: EditingApplication, errors: MutableList<Throwable>): BrowserApplication =
    NativeKitBrowser.open(app, BrowserWindowOptions(root, backend = WgpuBackend.Canvas2D, onError = errors::add))

private suspend fun referenceTextEngine(): TextEngine = TextEngine.open(
    listOf("Inter.ttf", "JetBrainsMono-Regular.ttf", "NotoSerif.ttf", "NotoSansArabic.ttf", "NotoSansHebrew.ttf")
        .map { browserResource("fonts/$it") })
private fun browserRenderScale(root: String): Double = js("{const canvas=document.getElementById(root).querySelector('canvas');return canvas.width/canvas.getBoundingClientRect().width;}")
private fun assertRect(expected: UiRect, actual: UiRect) {
    assertEquals(expected.x, actual.x, .03f)
    assertEquals(expected.y, actual.y, .03f)
    assertEquals(expected.width, actual.width, .03f)
    assertEquals(expected.height, actual.height, .03f)
}
private fun assertUnscrolledTextGeometry(node: UiSemantics, layout: TextLayout) {
    val geometry = assertNotNull(node.textGeometry)
    assertTrue(geometry.available)
    val originX = node.bounds.x + 12f
    val originY = node.bounds.y + (node.bounds.height - layout.metrics.height) / 2f
    val clip = UiRect(originX, originY, node.bounds.width - 24f, layout.metrics.height)
    val expected = layout.graphemeBoundaries.zipWithNext().flatMap { (start, end) ->
        layout.selection(start, end).mapNotNull { rect ->
            val clipped = UiRect(originX + rect.x, originY + rect.y, rect.width, rect.height).intersect(clip)
            if (clipped.width <= 0f || clipped.height <= 0f) null else Triple(start, end, clipped)
        }
    }
    assertTrue(expected.isNotEmpty())
    val visible = geometry.graphemes.filter { it.bounds.width > 0f }
    assertEquals(expected.map { it.first to it.second }, visible.map { it.start to it.end })
    for ((actual, reference) in visible.zip(expected)) assertRect(reference.third, actual.bounds)
    val caret = layout.caret(0, geometry.affinity)
    assertRect(UiRect(originX + caret.x, originY + caret.y, 0f, caret.height).intersect(clip), assertNotNull(geometry.caret))
}

private external interface BrowserEditorNode : JsAny {
    val connected: Boolean
    val value: String
    val selection: String
    val focused: Boolean
    fun select(start: Int, end: Int)
    fun beginComposition()
    fun replaceComposition(value: String, start: Int, end: Int)
    fun endComposition(value: String)
    fun lateInput(value: String)
}
private fun editorNode(root: String): BrowserEditorNode = js("""{
    const area=document.getElementById(root).querySelector('[data-nativekit-editor]');
    if(!area)throw new Error('SDK browser editor is missing');
    return {get connected(){return area.isConnected;},get value(){return area.value;},
        get selection(){return area.selectionStart+':'+area.selectionEnd;},get focused(){return document.activeElement===area;},
        select(start,end){area.setSelectionRange(start,end);area.dispatchEvent(new Event('select',{bubbles:true}));},
        beginComposition(){area.dispatchEvent(new CompositionEvent('compositionstart',{bubbles:true}));},
        replaceComposition(value,start,end){area.setRangeText(value,start,end,'end');
            area.dispatchEvent(new InputEvent('input',{bubbles:true,inputType:'insertCompositionText',data:value,isComposing:true}));},
        endComposition(value){area.dispatchEvent(new CompositionEvent('compositionend',{bubbles:true,data:value}));},
        lateInput(value){area.value=value;area.setSelectionRange(value.length,value.length);
            area.dispatchEvent(new InputEvent('input',{bubbles:true,inputType:'insertText',data:value}));}};
}""")

private external interface BrowserAccessibilityNode : JsAny {
    val connected: Boolean
    val focused: Boolean
    val focusEvents: Int
    val value: String
    val selection: String
    val checked: String?
    val disabled: String?
    val readOnly: String?
    val rangeValue: Double
    val x: Double
    val y: Double
    val width: Double
    val height: Double
    fun focus()
    fun notifyHeadlessFocus()
    fun lateFocus()
    fun click()
    fun key(value: String)
    fun select(start: Int, end: Int)
    fun echoSelection(start: Int, end: Int, direction: String)
    fun input(value: String, start: Int, end: Int)
}
private fun accessibilityNode(root: String, role: String, label: String): BrowserAccessibilityNode = js("""{
    const mount=document.getElementById(root),tree=mount.querySelector('[data-nativekit-accessibility]');
    if(!tree)throw new Error('SDK DOM accessibility tree is missing');
    const element=Array.from(tree.children).find(value=>value.getAttribute('role')===role&&value.getAttribute('aria-label')===label);
    if(!element)throw new Error('SDK accessibility node is missing: '+role+' '+label);
    const origin=()=>mount.querySelector('canvas').getBoundingClientRect();
    let focusEvents=0;element.addEventListener('focus',()=>focusEvents++);
    return {get focusEvents(){return focusEvents;},get connected(){return element.isConnected;},get focused(){return document.activeElement===element;},get value(){return element.value||'';},
        get selection(){return element.selectionStart+':'+element.selectionEnd;},get checked(){return element.getAttribute('aria-checked');},
        get disabled(){return element.getAttribute('aria-disabled');},get readOnly(){return element.getAttribute('aria-readonly');},
        get rangeValue(){return Number(element.getAttribute('aria-valuenow'));},
        get x(){return element.getBoundingClientRect().left-origin().left;},get y(){return element.getBoundingClientRect().top-origin().top;},
        get width(){return element.getBoundingClientRect().width;},get height(){return element.getBoundingClientRect().height;},
        focus(){element.focus({preventScroll:true});},
        notifyHeadlessFocus(){
            if(document.activeElement!==element)throw new Error('SDK accessibility element must actually be focused');
            if(focusEvents===0)element.dispatchEvent(new FocusEvent('focus'));
        },lateFocus(){element.dispatchEvent(new FocusEvent('focus'));},click(){element.click();},
        key(value){element.dispatchEvent(new KeyboardEvent('keydown',{bubbles:true,cancelable:true,key:value}));},
        select(start,end){element.setSelectionRange(start,end);element.dispatchEvent(new Event('select',{bubbles:true}));},
        echoSelection(start,end,direction){
            const actualDirection=element.selectionStart===element.selectionEnd?'none':element.selectionDirection==='backward'?'backward':'forward';
            if(element.selectionStart!==start||element.selectionEnd!==end||actualDirection!==direction)
                throw new Error('SDK readonly DOM selection does not match the published scene range: '+element.selectionStart+':'+element.selectionEnd+' '+actualDirection+' vs '+start+':'+end+' '+direction);
            element.dispatchEvent(new Event('select',{bubbles:true}));
        },
        input(value,start,end){element.value=value;element.setSelectionRange(start,end);
            element.dispatchEvent(new InputEvent('input',{bubbles:true,inputType:'insertText',data:value}));}};
}""")
// Only structural focus/selection diagnostics: never include editor or password contents.
private fun browserFocusState(root: String): String = js("""{
    const mount=document.getElementById(root),active=document.activeElement;
    const editor=mount?.querySelector('[data-nativekit-editor]');
    return JSON.stringify({activeTag:active?.tagName,activeRole:active?.getAttribute('role'),
        activeEditor:active?.hasAttribute('data-nativekit-editor'),activeInside:!!active&&!!mount?.contains(active),
        documentFocused:document.hasFocus(),editorActive:active===editor,editorCssFocused:!!editor?.matches(':focus'),
        editorSelection:editor?editor.selectionStart+':'+editor.selectionEnd:null});
}""")

private fun assertDomBounds(root: String, node: UiSemantics, dom: BrowserAccessibilityNode) {
    assertEquals(node.bounds.x.toDouble(), dom.x, .5)
    assertEquals(node.bounds.y.toDouble(), dom.y, .5)
    assertEquals(node.bounds.width.toDouble(), dom.width, .5)
    assertEquals(node.bounds.height.toDouble(), dom.height, .5)
    assertTrue(document.getElementById(root) != null)
}

/**
 * Actual SDK host/scene/DOM integration with fresh staged Rust text Wasm.
 * Scene grapheme/caret geometry is checked against an independent public engine; DOM checks
 * cover widget bounds/actions. The DOM bridge has no SDK character-range query, and these
 * synthetic composition events do not prove OS IME or screen-reader behavior.
 */
class BrowserEditorAccessibilityTest {
    @Test fun clippedBidiGeometryAndVisualCaretUseTheActualTextEngine() = runTest {
        verifyBrowserHostSourceAssets()
        val foreground = foregroundFixture(); val root = mount()
        val app = EditingApplication("abc سلام xyz", 90f); val errors = mutableListOf<Throwable>()
        var host: BrowserApplication? = null
        try {
            val running = openEditingHost(root, app, errors); host = running
            assertEquals(WgpuBackend.Canvas2D, running.capabilities.backend)
            assertTrue(running.readSnapshot().pixels.toSet().size > 10, "SDK scene snapshot must contain rendered widget pixels")
            val scene = running.window.scene
            scene.focus("editor"); assertTrue(scene.selectText(0)); running.readSnapshot()
            referenceTextEngine().use { engine ->
                val style = scene.theme.typography.body
                engine.layout(app.editing.value.text, TextStyle(style.size, style.lineHeight, browserRenderScale(root).toFloat(),
                    style.fontFamily ?: "sans", if (style.emphasized) 700 else 400, style.italic)).use { layout ->
                    val original = scene.semantics().single { it.key == "editor" }
                    assertUnscrolledTextGeometry(original, layout)
                    val logical = app.editing.value.text.indexOf('س')
                    assertTrue(scene.selectText(logical)); running.readSnapshot()
                    val before = assertNotNull(scene.semantics().single { it.key == "editor" }.textGeometry)
                    val expected = TextCaretGraph(layout).move(layout.caret(logical, before.affinity), TextCaretDirection.Left)
                    assertTrue(scene.key(UiKey.Left)); running.readSnapshot()
                    assertEquals(expected.offset, assertNotNull(scene.textSelection()).end)
                    assertEquals(expected.affinity, assertNotNull(scene.semantics().single { it.key == "editor" }.textGeometry).affinity)
                    assertTrue(scene.selectText(app.editing.value.text.length)); running.readSnapshot()
                    val shifted = assertNotNull(scene.semantics().single { it.key == "editor" }.textGeometry)
                    assertTrue(shifted.available); assertTrue(shifted.graphemes.any { it.rightToLeft })
                    assertNotEquals(original.textGeometry!!.graphemes.first().start, shifted.graphemes.first().start)
                    assertTrue(shifted.graphemes.all { it.start in layout.graphemeBoundaries && it.end in layout.graphemeBoundaries })
                    assertTrue(shifted.graphemes.all { it.bounds.x >= original.bounds.x + 12f && it.bounds.right <= original.bounds.right - 11.99f })
                }
            }
            assertTrue(errors.isEmpty(), errors.toString())
        } finally { try { host?.let { it.close(); it.awaitClosed() } } finally { removeMount(root); foreground.restore() } }
        assertEquals(1, app.closes)
    }

    @Test fun nativeEditorCompositionReplacesWholeGraphemesAndKeepsUtf16Selection() = runTest {
        verifyBrowserHostSourceAssets()
        val foreground = foregroundFixture(); val root = mount()
        val app = EditingApplication("a\u0301👨‍👩‍👧‍👦b سلام"); val errors = mutableListOf<Throwable>()
        var host: BrowserApplication? = null
        try {
            val running = openEditingHost(root, app, errors); host = running
            running.readSnapshot(); val scene = running.window.scene
            scene.focus("editor"); assertTrue(scene.requestKeyboard(), "requestKeyboard rejected editor; focused=" + scene.semantics().filter { it.focused }.map { it.key } + "; " + browserFocusState(root))
            val editor = editorNode(root)
            assertTrue(editor.focused, "requestKeyboard must focus the actual native editor before any snapshot; " + browserFocusState(root))
            repeat(3) { frame ->
                running.readSnapshot()
                assertTrue(editor.focused, "Native editor lost DOM focus after snapshot $frame; " + browserFocusState(root))
                assertTrue(scene.semantics().single { it.key == "editor" }.focused, "Background accessibility selection changed scene focus at snapshot $frame; " + browserFocusState(root))
            }
            editor.select(1, 1); running.readSnapshot()
            assertEquals(TextRange(0), scene.textSelection()); assertEquals("0:0", editor.selection)
            assertTrue(scene.selectText(2, 13), "Scene rejected family grapheme selection; " + browserFocusState(root)); running.readSnapshot()
            assertEquals("2:13", editor.selection)
            editor.beginComposition(); editor.replaceComposition("日", 2, 13); running.readSnapshot()
            assertEquals("a\u0301日b سلام", app.editing.value.text)
            assertEquals(TextRange(2, 3), app.editing.value.composition)
            assertEquals(TextRange(3), scene.textSelection())
            editor.replaceComposition("日本😀", 2, 3); running.readSnapshot()
            assertEquals("a\u0301日本😀b سلام", app.editing.value.text)
            assertEquals(TextRange(2, 6), app.editing.value.composition)
            editor.endComposition("日本😀"); running.readSnapshot()
            assertNull(app.editing.value.composition); assertEquals(TextRange(6), scene.textSelection())
            assertEquals(app.editing.value.text, editor.value); assertEquals("6:6", editor.selection)
            assertTrue(scene.selectText(5), "Scene rejected selection inside emoji surrogate pair; " + browserFocusState(root)); running.readSnapshot()
            assertEquals(TextRange(4), scene.textSelection()); assertEquals("4:4", editor.selection)
            assertTrue(scene.selectText(6), "Scene rejected selection after emoji; " + browserFocusState(root)); assertTrue(scene.key(UiKey.Backspace), "Scene rejected emoji Backspace; " + browserFocusState(root)); running.readSnapshot()
            assertEquals("a\u0301日本b سلام", app.editing.value.text)
            assertEquals(TextRange(4), scene.textSelection())
            assertTrue(errors.isEmpty(), errors.toString())
        } finally { try { host?.let { it.close(); it.awaitClosed() } } finally { removeMount(root); foreground.restore() } }
        assertEquals(1, app.closes)
    }

    @Test fun sdkDomAccessibilityRoutesActionsAndRetiresRemovedAndClosedNodes() = runTest {
        verifyBrowserHostSourceAssets()
        val foreground = foregroundFixture(); val root = mount()
        val app = EditingApplication("a\u0301🇺🇸b"); val errors = mutableListOf<Throwable>()
        var host: BrowserApplication? = null
        try {
            // A nonzero client origin catches accidental mixing of screen and scene coordinates.
            document.getElementById(root)!!.setAttribute("style", "position:fixed;left:37px;top:29px;width:390px;height:640px")
            val running = openEditingHost(root, app, errors); host = running
            assertTrue(running.readSnapshot().pixels.toSet().size > 10, "SDK scene snapshot must contain rendered widget pixels")
            val scene = running.window.scene
            val field = accessibilityNode(root, "textbox", "Document")
            val button = accessibilityNode(root, "button", "Apply")
            val toggle = accessibilityNode(root, "switch", "Sound")
            val slider = accessibilityNode(root, "slider", "Volume")
            val locked = accessibilityNode(root, "textbox", "Read only")
            val secret = accessibilityNode(root, "textbox", "Password")
            val blocked = accessibilityNode(root, "button", "Blocked")
            for ((key, dom) in listOf("editor" to field, "apply" to button, "sound" to toggle, "level" to slider))
                assertDomBounds(root, scene.semantics().single { it.key == key }, dom)
            assertEquals("false", toggle.checked); assertEquals(40.0, slider.rangeValue)
            assertEquals("true", locked.readOnly); assertEquals("true", blocked.disabled)
            assertEquals("", secret.value); assertNull(scene.semantics().single { it.key == "secret" }.value)
            val focusedBefore = scene.semantics().filter { it.focused }.map { it.key }
            field.focus()
            assertTrue(field.focused, "Accessibility textbox must receive DOM focus before any snapshot; " + browserFocusState(root))
            // An inactive headless OS window can change activeElement without emitting focus.
            // Preserve real DOM focus and notify the genuine SDK listener only when no event arrived.
            // This checks DOM action routing, not OS focus or screen-reader behavior.
            if (field.focusEvents == 0) field.notifyHeadlessFocus()
            val focusDiagnostic = " before=" + focusedBefore + "; DOM focus events=" + field.focusEvents
            assertTrue(scene.semantics().single { it.key == "editor" }.focused,
                "Accessibility Focus action did not immediately focus scene editor;" + focusDiagnostic +
                    "; current=" + scene.semantics().filter { it.focused }.map { it.key } + "; " + browserFocusState(root))
            repeat(3) { frame ->
                running.readSnapshot()
                assertTrue(field.focused, "Accessibility textbox lost DOM focus after snapshot $frame; " + browserFocusState(root))
                assertTrue(scene.semantics().single { it.key == "editor" }.focused, "Accessibility Focus action did not retain scene editor focus at snapshot $frame;" + focusDiagnostic + "; current=" + scene.semantics().filter { it.focused }.map { it.key } + "; DOM focus events now=" + field.focusEvents + "; " + browserFocusState(root))
            }
            // Model publication can queue select after the update guard clears. An event carrying
            // that already-published selection must not behave like a new user selection action.
            val lockedSelection = assertNotNull(scene.semantics().single { it.key == "locked" }.selection)
            assertEquals("${lockedSelection.min}:${lockedSelection.max}", locked.selection,
                "Readonly DOM selection must match the published scene range before echo")
            val lockedDirection = when {
                lockedSelection.collapsed -> "none"
                lockedSelection.start > lockedSelection.end -> "backward"
                else -> "forward"
            }
            locked.echoSelection(lockedSelection.min, lockedSelection.max, lockedDirection); running.readSnapshot()
            assertTrue(field.focused, "Readonly selection model echo $lockedSelection/$lockedDirection stole DOM focus; " + browserFocusState(root))
            assertTrue(scene.semantics().single { it.key == "editor" }.focused, "Readonly selection model echo $lockedSelection/$lockedDirection stole scene focus; " + browserFocusState(root))
            field.select(1, 2); running.readSnapshot()
            assertEquals(TextRange(0, 2), scene.textSelection()); assertEquals("0:2", field.selection)
            field.input("x👨‍👩‍👧‍👦y سلام", 2, 2); running.readSnapshot()
            assertEquals("x👨‍👩‍👧‍👦y سلام", app.editing.value.text)
            assertEquals(TextRange(1), scene.textSelection()); assertEquals("1:1", field.selection)
            button.click(); toggle.click(); slider.focus(); slider.key("ArrowRight"); blocked.click(); locked.input("forbidden", 9, 9)
            running.readSnapshot()
            assertEquals(1, app.clicks); assertTrue(app.checked.value, "Accessibility switch Activate action did not change checked state"); assertEquals(45f, app.level.value)
            assertEquals("true", toggle.checked); assertEquals(45.0, slider.rangeValue)
            assertEquals(0, app.forbiddenEdits); assertEquals("Locked", locked.value)
            // Retain genuine SDK nodes across removal/close and send late events to their old listeners.
            scene.focus("editor"); assertTrue(scene.requestKeyboard(), "requestKeyboard rejected editor; focused=" + scene.semantics().filter { it.focused }.map { it.key } + "; " + browserFocusState(root)); running.readSnapshot()
            val nativeEditor = editorNode(root)
            val retained = app.editing.value.text
            app.showEditor.value = false; running.readSnapshot()
            assertFalse(field.connected)
            field.input("late removed field", 0, 0); running.readSnapshot()
            assertEquals(retained, app.editing.value.text)
            running.close(); running.awaitClosed()
            assertEquals(LifecycleState.Destroyed, running.window.lifecycle.state.value)
            assertFalse(button.connected); assertFalse(nativeEditor.connected)
            assertNull(document.getElementById(root)!!.querySelector("[data-nativekit-accessibility]"))
            assertNull(document.getElementById(root)!!.querySelector("[data-nativekit-editor]"))
            button.click(); nativeEditor.lateInput("late closed editor")
            assertEquals(1, app.clicks); assertEquals(retained, app.editing.value.text)
            assertTrue(errors.isEmpty(), errors.toString())
        } finally { try { host?.let { it.close(); it.awaitClosed() } } finally { removeMount(root); foreground.restore() } }
        assertEquals(1, app.closes)
    }

    @Test fun retiredAccessibilityNodesCannotTargetRecreatedSemanticKeys() = runTest {
        verifyBrowserHostSourceAssets()
        val foreground = foregroundFixture(); val root = mount()
        val app = EditingApplication("original"); val errors = mutableListOf<Throwable>()
        var host: BrowserApplication? = null
        try {
            val running = openEditingHost(root, app, errors); host = running
            running.readSnapshot()
            val scene = running.window.scene
            val oldField = accessibilityNode(root, "textbox", "Document")
            val oldButton = accessibilityNode(root, "button", "Apply")
            app.showEditor.value = false; app.showApply.value = false; running.readSnapshot()
            assertFalse(oldField.connected); assertFalse(oldButton.connected)
            app.editing.value = TextFieldValue("recreated")
            app.showEditor.value = true; app.showApply.value = true; running.readSnapshot()
            val field = accessibilityNode(root, "textbox", "Document")
            val button = accessibilityNode(root, "button", "Apply")
            assertTrue(field.connected); assertTrue(button.connected)
            assertFalse(oldField.connected); assertFalse(oldButton.connected)
            field.input("new field works", 3, 3); button.click(); running.readSnapshot()
            assertEquals("new field works", app.editing.value.text); assertEquals(1, app.clicks)

            val slider = accessibilityNode(root, "slider", "Volume")
            slider.focus(); assertTrue(slider.focused)
            if (slider.focusEvents == 0) slider.notifyHeadlessFocus()
            running.readSnapshot()
            assertTrue(scene.semantics().single { it.key == "level" }.focused)
            val retained = app.editing.value
            // Simulate delayed events retained by the browser/AT across remove and same-key re-add.
            // Focus is deliberately delivered to the retired node, never directly to the scene.
            oldField.input("late old editor", 4, 4); oldField.select(1, 2); oldField.lateFocus()
            oldButton.click(); oldButton.key("Enter"); oldButton.lateFocus()
            running.readSnapshot()
            assertEquals(retained, app.editing.value, "Retired editor actions must not target its recreated semantic key")
            assertEquals(1, app.clicks, "Retired button actions must not activate its recreated semantic key")
            assertTrue(scene.semantics().single { it.key == "level" }.focused, "Retired focus/select events must not change scene focus")
            assertTrue(slider.focused, "Retired callbacks must not move current DOM focus")
            field.input("current field still works", 2, 2); button.click(); running.readSnapshot()
            assertEquals("current field still works", app.editing.value.text); assertEquals(2, app.clicks)

            // A password change replaces the DOM element without removing the semantic key.
            app.editorPassword.value = true; running.readSnapshot()
            val password = accessibilityNode(root, "textbox", "Document")
            assertFalse(field.connected); assertTrue(password.connected); assertEquals("", password.value)
            assertNull(scene.semantics().single { it.key == "editor" }.value)
            val toggle = accessibilityNode(root, "switch", "Sound")
            toggle.focus(); assertTrue(toggle.focused)
            if (toggle.focusEvents == 0) toggle.notifyHeadlessFocus()
            running.readSnapshot()
            val beforePasswordEdit = app.editing.value
            field.input("stale plain editor", 1, 1); field.select(0, 1); field.lateFocus()
            running.readSnapshot()
            assertEquals(beforePasswordEdit, app.editing.value, "Replaced plain-text callbacks must not modify the new password editor")
            assertTrue(scene.semantics().single { it.key == "sound" }.focused)
            assertTrue(toggle.focused)
            password.input("current password editor works", 3, 3); button.click(); running.readSnapshot()
            assertEquals("current password editor works", app.editing.value.text); assertEquals(3, app.clicks)
            assertNull(scene.semantics().single { it.key == "editor" }.value)
            running.close(); running.awaitClosed()
            val closedValue = app.editing.value
            assertFalse(password.connected); assertFalse(button.connected)
            password.input("late closed editor", 1, 1); password.select(0, 1); password.lateFocus()
            button.click(); button.key("Enter"); button.lateFocus()
            assertEquals(closedValue, app.editing.value); assertEquals(3, app.clicks)
            assertTrue(errors.isEmpty(), errors.toString())
        } finally { try { host?.let { it.close(); it.awaitClosed() } } finally { removeMount(root); foreground.restore() } }
        assertEquals(1, app.closes)
    }
}
