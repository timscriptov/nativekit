package com.mcal.ui

import com.mcal.ui.lazy.LazyListState
import com.mcal.ui.platform.testTag
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.*
import kotlin.test.*

class LazyTimelineAnchorTest {
    @Test fun mediaHeaderPaginationAndOverlayRetainTheSameMessageAndPixelOffset(){
        val header=mutableStateOf(false);val visible=mutableStateOf(true)
        val messages=mutableStateOf((0 until 40).map{"message-$it"})
        val list=LazyListState()
        val scene=UiScene(UiTextMeasurer{text,_->text.length*8f})
        scene.setContent{
            val hasHeader=scene.readSnapshot{header.value};val hasList=scene.readSnapshot{visible.value};val rows=scene.readSnapshot{messages.value}
            Column(Modifier.fillMaxSize(),gap=0f){
            if(hasHeader)Spacer(Modifier.fillMaxWidth().height(80f))
            if(hasList)LazyColumn(Modifier.fillMaxWidth().weight().testTag("timeline"),state=list,gap=12f){
                items(rows,key={it}){id->Box(Modifier.fillMaxWidth().height(200f)){Text(id)}}
            }
        }}
        scene.prepare(390f,600f);list.scrollToItem(12,150f);scene.prepare(390f,600f)
        fun checkAnchor(){assertEquals("message-12",list.firstVisibleItemKey);assertEquals(150f,list.firstVisibleItemScrollOffset,.1f)}
        checkAnchor()
        header.value=true;scene.prepare(390f,600f);checkAnchor()
        messages.value=listOf("older-2","older-1")+messages.value;scene.prepare(390f,600f);checkAnchor()
        assertEquals(14,list.firstVisibleItemIndex)
        visible.value=false;scene.prepare(390f,600f)
        visible.value=true;scene.prepare(390f,600f);checkAnchor()
        header.value=false;scene.prepare(390f,600f);checkAnchor()
    }
}
