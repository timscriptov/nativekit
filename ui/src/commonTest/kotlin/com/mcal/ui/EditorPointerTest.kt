package com.mcal.ui
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.UiScene
import com.mcal.ui.platform.testTag
import kotlin.test.*

class EditorPointerTest {
    @Test fun drawingReceivesLocalCoordinatesAndOwnsTheGesture(){
        val samples=mutableListOf<Triple<Float,Float,Int>>();var clicks=0
        val scene=UiScene(UiTextMeasurer{_,_->10f});scene.setContent{Box(Modifier.width(200f).height(100f).testTag("canvas").pointerSurface{x,y,phase->samples+=Triple(x,y,phase)}.clickable{clicks++}){}}
        scene.prepare(390f,844f);val rect=assertNotNull(scene.bounds("canvas"));scene.pointerDown(1,rect.x+50,rect.y+25);scene.pointerMove(1,rect.x+150,rect.y+75);scene.pointerUp(1,rect.x+150,rect.y+75)
        assertEquals(Triple(.25f,.25f,0),samples.first());assertEquals(Triple(.75f,.75f,2),samples.last());assertEquals(0,clicks);assertFalse(samples.any{it.third==3})
    }
    @Test fun aCancelledDrawingGestureCannotBecomeAClick(){
        val phases=mutableListOf<Int>();var clicks=0;val scene=UiScene(UiTextMeasurer{_,_->10f})
        scene.setContent{Box(Modifier.width(200f).height(100f).pointerSurface{_,_,phase->phases+=phase}.clickable{clicks++}){}};scene.prepare(390f,844f);scene.pointerDown(1,30f,30f);scene.cancelPointer();scene.pointerUp(1,30f,30f)
        assertEquals(listOf(0,3),phases);assertEquals(0,clicks)
    }
}
