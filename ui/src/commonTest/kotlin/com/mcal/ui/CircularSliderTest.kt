package com.mcal.ui

import com.mcal.ui.layout.*
import com.mcal.ui.platform.testTag
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.UiScene
import com.mcal.ui.runtime.mutableStateOf
import kotlin.test.*

class CircularSliderTest {
    @Test fun theCenterRemainsTappableAndVerticalRingDraggingSeeks(){
        val value=mutableStateOf(0f);var taps=0
        val scene=UiScene(UiTextMeasurer{text,_->text.length*8f})
        scene.setContent{Box(Modifier.size(240f)){
            Box(Modifier.fillMaxSize().clickable{taps++}){}
            CircularSlider(value.value,{value.value=it},Modifier.size(240f).testTag("ring"))
        }}
        scene.prepare(240f,240f)
        fun tap(x:Float,y:Float){scene.pointerDown(1,x,y);scene.pointerUp(1,x,y);scene.prepare(240f,240f)}
        tap(120f,120f);assertEquals(1,taps);assertEquals(0f,value.value)
        tap(235f,120f);assertEquals(.25f,value.value,.01f)
        scene.pointerDown(1,235f,120f);scene.pointerMove(1,120f,235f);scene.pointerUp(1,120f,235f)
        assertEquals(.5f,value.value,.01f);assertEquals(1,taps)
        scene.prepare(240f,240f);tap(5f,120f);assertEquals(.75f,value.value,.01f)
    }
}
