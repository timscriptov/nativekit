package com.mcal.ui

import com.mcal.ui.platform.testTag
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.*
import com.mcal.ui.semantics.*
import com.mcal.ui.text.PasswordVisualTransformation
import com.mcal.ui.text.TextRange
import kotlinx.serialization.json.*
import kotlin.test.*

class AccessibilitySemanticsTest {
    @Test fun accessibilityEditsRouteToControlledStateAndRemovedNodesRejectLateActions() {
        val text = mutableStateOf("hello")
        val visible = mutableStateOf(true)
        val scene = UiScene(UiTextMeasurer { value,_ -> value.length*8f })
        scene.setContent { if(visible.value) TextField(text.value, {text.value=it}, Modifier.width(200f).height(48f).testTag("editor")) }
        scene.prepare(300f,100f)
        assertTrue(scene.performAccessibilityAction(UiAccessibilityRequest("editor",UiAccessibilityAction.SetText,"new",TextRange(1))))
        assertEquals("new",text.value)
        assertEquals(TextRange(1),scene.textSelection())
        visible.value=false;scene.prepare(300f,100f)
        assertFalse(scene.performAccessibilityAction(UiAccessibilityRequest("editor",UiAccessibilityAction.SetText,"late")))
        scene.close()
        assertFalse(scene.performAccessibilityAction(UiAccessibilityRequest("editor",UiAccessibilityAction.Focus)))
    }
    @Test fun passwordSemanticsNeverExportTheSecretAndReadOnlyFieldsRejectEdits() {
        val scene = UiScene(UiTextMeasurer { value,_ -> value.length*8f })
        scene.setContent {
            TextField("secret",{},Modifier.width(200f).height(48f).testTag("secret"),visualTransformation=PasswordVisualTransformation())
        }
        scene.prepare(300f,100f)
        val node=scene.semantics().single{it.key=="secret"}
        assertTrue(node.password);assertNull(node.value)
        val encoded=scene.semantics().encodeAccessibilitySnapshot()
        val snapshot=Json.parseToJsonElement(encoded).jsonArray.single().jsonObject
        assertFalse("value" in snapshot)
        scene.close()
    }
    @Test fun geometrySnapshotKeepsSourceUtf16RectanglesAndNeverSerializesPasswordGeometry() {
        val geometry=UiSemanticsTextGeometry(listOf(UiSemanticsGrapheme(1,12,com.mcal.ui.geometry.UiRect(10f,20f,22f,28f),true)),
            caret=com.mcal.ui.geometry.UiRect(10f,20f,0f,28f),caretOffset=12,affinity=com.mcal.text.CaretAffinity.Before,
            lines=listOf(TextRange(0,13)))
        val node=UiSemantics("editor",UiSemantics.Role.TextField,"Editor",true,true,"a👨‍👩‍👧‍👦b",com.mcal.ui.geometry.UiRect(0f,0f,100f,48f),textGeometry=geometry)
        val encoded=Json.parseToJsonElement(listOf(node).encodeAccessibilitySnapshot()).jsonArray.single().jsonObject
        val data=encoded.getValue("textGeometry").jsonObject
        assertEquals(12,data.getValue("caretOffset").jsonPrimitive.int)
        assertEquals("Before",data.getValue("affinity").jsonPrimitive.content)
        val character=data.getValue("graphemes").jsonArray.single().jsonArray
        assertEquals(1,character[0].jsonPrimitive.int);assertEquals(12,character[1].jsonPrimitive.int)
        assertTrue(character[6].jsonPrimitive.boolean)
        val secret=Json.parseToJsonElement(listOf(node.copy(password=true)).encodeAccessibilitySnapshot()).jsonArray.single().jsonObject
        assertFalse("textGeometry" in secret);assertFalse("value" in secret)
    }

}
