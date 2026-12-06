package com.mcal.ui

import com.mcal.ui.platform.testTag
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.UiScene
import kotlin.test.*

class BottomSheetTest {
    @Test fun sheetUsesViewportBottomAndKeepsTheApprovedTwentyPixelSideInsets(){
        val scene=UiScene(UiTextMeasurer{_,_->10f});scene.theme=scene.theme.copy(motionEnabled=false)
        scene.setContent{BottomSheet({},400f,Modifier.testTag("sheet")){Text("Title",Modifier.fillMaxWidth().height(32f).testTag("sheet-title"))}}
        for(width in listOf(390f,820f)){
            scene.prepare(width,844f);scene.prepare(width,844f)
            val sheet=assertNotNull(scene.bounds("sheet"));val title=assertNotNull(scene.bounds("sheet-title"))
            assertEquals(minOf(width,520f),sheet.width);assertEquals(444f,sheet.y)
            assertEquals(sheet.x+20f,title.x);assertEquals(sheet.width-40f,title.width)
            assertEquals(1,scene.modalCount)
        }
    }
}
