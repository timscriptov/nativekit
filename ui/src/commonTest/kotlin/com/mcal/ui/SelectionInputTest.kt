package com.mcal.ui

import com.mcal.ui.input.UiKey
import com.mcal.ui.platform.testTag
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.UiScene
import com.mcal.ui.runtime.mutableStateOf
import kotlin.test.*

class SelectionInputTest {
    @Test fun systemBackDismissesThePickerBeforeItsUnderlyingScreen(){
        val open=mutableStateOf(true);var backgroundTaps=0
        val scene=UiScene(UiTextMeasurer{_,_->10f});scene.theme=scene.theme.copy(motionEnabled=false)
        scene.setContent{TextButton({backgroundTaps++},Modifier.width(200f).height(48f)){Text("Profile")}
            if(open.value)AlertDialog(onDismissRequest={open.value=false},title={Text("Birthday")},text={Text("Date picker")},confirmButton={TextButton({open.value=false}){Text("Save")}})
        }
        scene.prepare(390f,844f);assertTrue(scene.dismissModal());assertFalse(open.value);scene.prepare(390f,844f)
        assertFalse(scene.dismissModal());assertEquals(0,backgroundTaps)
    }
    @Test fun aDialogInsideAScrolledFormIsPlacedAboveTheEntireViewport(){
        val open=mutableStateOf(true);var backgroundTaps=0
        val scene=UiScene(UiTextMeasurer{_,_->10f});scene.theme=scene.theme.copy(motionEnabled=false)
        scene.setContent{Column(Modifier.width(390f).height(844f)){
            ScrollColumn(Modifier.weight()){
                TextButton({backgroundTaps++},Modifier.height(48f)){Text("Profile")}
                Spacer(Modifier.height(580f))
                if(open.value)AlertDialog(onDismissRequest={open.value=false},title={Text("Birthday")},text={DatePicker(UiDate(15,4,2000),{},(1..12).map{it.toString()})},confirmButton={Button({open.value=false},Modifier.fillMaxWidth().height(48f).testTag("date-save")){Text("Save")}})
            }
            TextButton({backgroundTaps++},Modifier.height(64f)){Text("Navigation")}
        }}
        scene.prepare(390f,844f)
        val save=assertNotNull(scene.bounds("date-save"));assertTrue(save.y>=0f && save.bottom<=844f)
        assertEquals(1,scene.modalCount)
        scene.pointerDown(1,save.x+20f,save.y+20f);scene.pointerUp(1,save.x+20f,save.y+20f)
        assertFalse(open.value);assertEquals(0,backgroundTaps);scene.prepare(390f,844f);assertEquals(0,scene.modalCount)
    }
    @Test fun selectionKeepsTheLayoutButOwnsNestedMediaTouchesAndKeyboard(){
        val selected=mutableStateOf(true);var selectedTaps=0;var playbackTaps=0
        val scene=UiScene(UiTextMeasurer{_,_->10f});scene.theme=scene.theme.copy(motionEnabled=false)
        scene.setContent{Surface(Modifier.width(220f).height(90f).testTag("message").clickable{selectedTaps++}.interceptInput(selected.value)){
            TextButton({playbackTaps++},Modifier.width(170f).height(48f).testTag("play")){Text("Play")}
        }}
        scene.prepare(390f,200f);val before=assertNotNull(scene.bounds("play"))
        scene.pointerDown(1,before.x+20,before.y+20);scene.pointerUp(1,before.x+20,before.y+20)
        assertEquals(1,selectedTaps);assertEquals(0,playbackTaps)
        scene.key(UiKey.Tab);assertEquals("message",scene.focusedKey);scene.key(UiKey.Enter)
        assertEquals(2,selectedTaps);assertEquals(0,playbackTaps)
        selected.value=false;scene.prepare(390f,200f);assertEquals(before,scene.bounds("play"))
        scene.pointerDown(2,before.x+20,before.y+20);scene.pointerUp(2,before.x+20,before.y+20)
        assertEquals(1,playbackTaps)
    }
    @Test fun searchFocusWaitsForLayoutAndDoesNotStealFocusOnRecomposition(){
        val scene=UiScene(UiTextMeasurer{_,_->10f})
        scene.setContent{Column(Modifier.fillMaxWidth()){
            TextField("",{},Modifier.width(200f).height(48f).testTag("search"));FocusOnEnter("search")
            TextField("",{},Modifier.width(200f).height(48f).testTag("other"))
        }}
        scene.prepare(390f,200f);assertEquals("search",scene.focusedKey)
        scene.focus("other");scene.invalidate();scene.prepare(390f,200f);assertEquals("other",scene.focusedKey)
    }
}
