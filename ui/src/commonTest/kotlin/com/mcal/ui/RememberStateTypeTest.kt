package com.mcal.ui

import com.mcal.ui.lazy.LazyListState
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.*
import kotlin.test.*

class RememberStateTypeTest {
    @Test fun arrivingPinnedHeaderCannotAliasTextStateWithTheTimelineState(){
        val pinned=mutableStateOf(false)
        val scene=UiScene(UiTextMeasurer{_,_->0f})
        var observed:LazyListState?=null
        scene.setContent{
            if(scene.readSnapshot{pinned.value})Text("Pinned message")
            val list=rememberLazyListState()
            val last=remember{mutableStateOf("last-message")}
            assertEquals("last-message",last.value)
            observed=list
            LazyColumn(Modifier.fillMaxSize(),state=list){items(20){Text("Message $it")}}
        }
        scene.prepare(390f,844f);assertNotNull(observed)
        repeat(4){pinned.value=!pinned.value;scene.prepare(390f,844f);assertNotNull(observed)}
    }
}
