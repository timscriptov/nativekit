package com.mcal.ui

import com.mcal.ui.geometry.UiRect
import com.mcal.ui.input.UiKey
import com.mcal.ui.platform.testTag
import com.mcal.ui.render.UiCanvas
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.UiScene
import com.mcal.ui.theme.*
import com.mcal.ui.widget.*
import kotlin.test.*

class SkeletonTest {
    private data class Fill(val bounds:UiRect,val radius:Float,val clip:UiRect?,val color:Int)
    private class Canvas:UiCanvas {
        val fills=mutableListOf<Fill>()
        val clips=mutableListOf<UiRect>()
        override fun pushClip(rect:UiRect){clips+=clips.lastOrNull()?.intersect(rect) ?: rect}
        override fun popClip(){clips.removeAt(clips.lastIndex)}
        override fun roundRect(rect:UiRect,radius:Float,color:Int){fills+=Fill(rect,radius,clips.lastOrNull(),color)}
        override fun strokeRoundRect(rect:UiRect,radius:Float,width:Float,color:Int){}
        override fun line(x1:Float,y1:Float,x2:Float,y2:Float,width:Float,color:Int){}
        override fun glassRect(rect:UiRect,radius:Float,tint:Int){}
        override fun image(image:UiImage,rect:UiRect,tint:Int){}
        override fun image(image:UiImage,rect:UiRect,tint:Int,source:UiRect,cornerRadius:Float){}
        override fun text(text:String,x:Float,y:Float,style:UiTextStyle,color:Int){}
    }

    @Test fun waveAnimatesWithoutRecompositionRelayoutOrFocusAndRespectsReducedMotion(){
        for(colors in listOf(UiColors.Light,UiColors.Dark)){
            val scene=UiScene(UiTextMeasurer{_,_->0f})
            scene.theme=UiTheme(colors=colors)
            scene.setContent{Skeleton(Modifier.width(180f).height(48f).testTag("loading"),radius=24f)}
            scene.prepare(240f,120f)
            assertTrue(scene.needsAnimationFrame)
            val initial=scene.bounds("loading");val compositions=scene.compositionCount;val layouts=scene.layoutCount
            val canvas=Canvas();scene.draw(canvas,0f);val first=canvas.fills.toList()
            repeat(8){canvas.fills.clear();scene.draw(canvas,.1f)}
            assertNotEquals(first,canvas.fills)
            assertEquals(initial,scene.bounds("loading"))
            assertEquals(compositions,scene.compositionCount);assertEquals(layouts,scene.layoutCount)
            scene.key(UiKey.Tab);assertNull(scene.focusedKey)
            val bounds=assertNotNull(initial)
            canvas.fills.drop(1).forEach{strip->
                assertEquals(bounds,strip.bounds);assertEquals(24f,strip.radius)
                val clip=assertNotNull(strip.clip)
                assertTrue(clip.x>=bounds.x && clip.right<=bounds.right)
                assertEquals(bounds.y,clip.y);assertEquals(bounds.height,clip.height)
            }
            assertTrue(canvas.clips.isEmpty())
            scene.theme=scene.theme.copy(motionEnabled=false);scene.prepare(240f,120f)
            assertFalse(scene.needsAnimationFrame)
            canvas.fills.clear();scene.draw(canvas,.1f);val reduced=canvas.fills.toList()
            assertEquals(1,reduced.size)
            canvas.fills.clear();scene.draw(canvas,.1f);assertEquals(reduced,canvas.fills)
            scene.setContent{Spacer(Modifier.size(20f))};scene.prepare(240f,120f)
            assertFalse(scene.needsAnimationFrame)
        }
    }
}
