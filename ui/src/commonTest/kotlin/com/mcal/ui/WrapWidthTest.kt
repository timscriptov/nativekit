package com.mcal.ui

import com.mcal.ui.platform.testTag
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.UiScene
import com.mcal.ui.widget.UiIcons
import kotlin.test.*

class WrapWidthTest {
    @Test fun anIntrinsicModeBadgeDoesNotConsumeTheAdjacentChatTitle(){
        for(width in listOf(280f,390f))for(label in listOf("Обычный","Secret")){
            val scene=UiScene(UiTextMeasurer{value,_->value.length*5f})
            scene.setContent{Row(Modifier.fillMaxWidth().height(72f),gap=8f){
                Text("Избранное",Modifier.weight().testTag("title"),maxLines=1)
                Row(Modifier.wrapContentWidth().padding(2f).testTag("badge"),gap=7f){Icon(UiIcons.Cloud,null,Modifier.size(12f));Text(label,maxLines=1)}
            }}
            scene.prepare(width,100f)
            val title=assertNotNull(scene.bounds("title"));val badge=assertNotNull(scene.bounds("badge"))
            assertEquals(12f+7f+label.length*5f+4f,badge.width,.01f)
            assertEquals(width-8f-badge.width,title.width,.01f)
            assertTrue(title.width>100f);assertEquals(title.right+8f,badge.x,.01f)
        }
    }
}
