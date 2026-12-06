package com.mcal.ui

import com.mcal.ui.input.UiKey
import com.mcal.ui.platform.testTag
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.UiScene
import com.mcal.ui.runtime.mutableStateOf
import kotlin.test.*

class PopoverFocusTest {
    @Test fun anInitiallyOpenPopoverTracksItsFirstPlacementAndResizeWithReducedMotion(){
        val scene=UiScene(UiTextMeasurer{_,_->10f})
        scene.theme=scene.theme.copy(motionEnabled=false)
        scene.setContent{
            Column(Modifier.fillMaxWidth()){
                Spacer(Modifier.height(180f))
                TextButton({},Modifier.fillMaxWidth().height(48f).testTag("more")){Text("More")}
            }
            DropdownMenu(true,{},"more",Modifier.width(160f).height(120f).testTag("menu")){
                TextButton({},Modifier.fillMaxWidth().height(48f)){Text("Option")}
            }
        }
        for(width in listOf(390f,520f)){
            scene.prepare(width,844f)
            assertTrue(scene.needsAnimationFrame)
            scene.prepare(width,844f)
            assertEquals(assertNotNull(scene.bounds("more")).bottom+6f,assertNotNull(scene.bounds("menu")).y)
            assertFalse(scene.needsAnimationFrame)
            val compositions=scene.compositionCount
            scene.prepare(width,844f)
            assertEquals(compositions,scene.compositionCount)
        }
    }
    @Test fun dismissingAKeyboardPopoverRestoresItsTriggerWithoutMovingThePage(){
        val scene=UiScene(UiTextMeasurer{_,_->10f});val expanded=mutableStateOf(false)
        scene.setContent{
            TextButton({expanded.value=true},Modifier.width(100f).height(48f).testTag("more")){Text("More")}
            DropdownMenu(scene.readSnapshot{expanded.value},{expanded.value=false},"more",Modifier.width(160f).height(120f)){
                TextButton({},Modifier.fillMaxWidth().height(48f).testTag("option")){Text("Option")}
            }
        }
        scene.prepare(390f,844f);scene.key(UiKey.Tab);assertEquals("more",scene.focusedKey)
        val anchor=scene.bounds("more")
        scene.key(UiKey.Enter);scene.prepare(390f,844f)
        assertEquals("option",scene.focusedKey)
        scene.key(UiKey.Escape);scene.prepare(390f,844f)
        assertEquals("more",scene.focusedKey);assertEquals(anchor,scene.bounds("more"))
    }
}
