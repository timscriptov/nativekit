package com.mcal.ui

import com.mcal.ui.input.UiKey
import com.mcal.ui.platform.testTag
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.UiScene
import com.mcal.ui.runtime.mutableStateOf
import kotlin.test.*

class DatePickerTest {
    @Test fun changingMonthOrYearClampsTheDayAndFullDatesRespectCalendarRules(){
        assertEquals(UiDate(29,2,2000),UiDate(31,1,2000).withMonth(2))
        assertEquals(UiDate(28,2,1900),UiDate(29,2,2000).withYear(1900))
        assertEquals(UiDate(30,4,2026),UiDate(31,3,2026).withMonth(4))
        assertEquals(UiDate(1,1,1970),UiDate.fromEpochMillis(0));assertEquals(UiDate(31,12,1969),UiDate.fromEpochMillis(-1))
        assertFailsWith<IllegalArgumentException>{UiDate(29,2,2025)}
        assertEquals(UiDate(5,12,2026),UiDate(15,12,2026).atMost(UiDate(5,12,2026)))
    }
    @Test fun wheelUsesOneSelectionForKeyboardMouseAndTouch(){
        val selected=mutableStateOf(0);val scene=UiScene(UiTextMeasurer{_,_->10f});scene.theme=scene.theme.copy(motionEnabled=false)
        scene.setContent{WheelPicker((1..31).map{it.toString()},selected.value,{selected.value=it},Modifier.width(150f).testTag("wheel"))}
        scene.prepare(200f,260f);scene.key(UiKey.Tab);assertEquals("wheel",scene.focusedKey)
        scene.key(UiKey.Down);scene.prepare(200f,260f);assertEquals(1,selected.value)
        scene.pointerDown(1,75f,155f);scene.pointerUp(1,75f,155f);scene.prepare(200f,260f);assertEquals(2,selected.value)
        assertTrue(scene.wheel(75f,110f,44f));scene.prepare(200f,260f);assertEquals(3,selected.value)
        scene.wheel(75f,110f,22f);scene.prepare(200f,260f);assertEquals(3,selected.value)
        scene.wheel(75f,110f,22f);scene.prepare(200f,260f);assertEquals(4,selected.value)
    }
}
