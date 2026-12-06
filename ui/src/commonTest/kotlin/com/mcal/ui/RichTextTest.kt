package com.mcal.ui

import com.mcal.ui.geometry.UiRect
import com.mcal.ui.layout.UiRichText
import com.mcal.ui.render.*
import com.mcal.ui.runtime.UiScene
import com.mcal.ui.text.*
import com.mcal.ui.theme.UiTextStyle
import com.mcal.ui.widget.UiImage
import kotlin.test.*

class RichTextTest {
    @Test fun aLinkInsideAHiddenSpoilerRevealsBeforeItCanBeOpened(){
        val value=AnnotatedString("secret link",listOf(
            AnnotatedString.Range(SpanStyle(hidden=true,tag="spoiler"),0,11),
            AnnotatedString.Range(SpanStyle(tag="url"),7,11)))
        val layout=UiRichText.layout(value,UiTextStyle(16f,20f),200f,UiTextMeasurer{text,_->text.length*8f})
        assertEquals("spoiler",layout.tagAt(70f,5f,20f))
    }
    @Test fun styledAdvancesControlWrappingAndLinksUseTheDrawnRunBounds(){
        val value=AnnotatedString("A bold Z",listOf(AnnotatedString.Range(SpanStyle(emphasized=true,tag="link"),2,6)))
        val style=UiTextStyle(16f,20f)
        val layout=UiRichText.layout(value,style,60f,UiTextMeasurer{text,font->text.length*if(font.emphasized)12f else 8f})
        assertEquals(3,layout.lines.size)
        assertEquals("link",layout.tagAt(30f,25f,20f))
        assertNull(layout.tagAt(59f,25f,20f))
        assertTrue(layout.lines[1].runs.first().style.emphasized)
    }
    @Test fun aHiddenSpoilerDoesNotSubmitTextOrEmojiPixelsToTheRenderer(){
        val scene=UiScene(UiTextMeasurer{text,_->text.length*8f})
        scene.setContent {Text(AnnotatedString("hidden 😀",listOf(AnnotatedString.Range(SpanStyle(hidden=true,background=0xff888888.toInt()),0,9))))}
        scene.prepare(300f,100f);val canvas=RichCanvas();scene.draw(canvas)
        assertTrue(canvas.texts.isEmpty());assertEquals(0,canvas.images)
    }
    @Test fun aCodeRunKeepsSpacesAndDoesNotSplitAnEmojiSequence(){
        val value=AnnotatedString("  👨‍👩‍👧‍👦 x",listOf(AnnotatedString.Range(SpanStyle(monospace=true),0,15)))
        val layout=UiRichText.layout(value,UiTextStyle(16f,20f),18f,UiTextMeasurer{text,_->if("👨" in text)16f else text.length*6f})
        assertTrue(layout.lines.flatMap{it.runs}.any{"👨‍👩‍👧‍👦" in it.text})
        assertTrue(layout.lines.first().runs.first().text.startsWith("  "))
    }
}
private class RichCanvas:UiCanvas {
    val texts=mutableListOf<String>();var images=0
    override fun pushClip(rect:UiRect){};override fun popClip(){}
    override fun roundRect(rect:UiRect,radius:Float,color:Int){};override fun strokeRoundRect(rect:UiRect,radius:Float,width:Float,color:Int){}
    override fun line(x1:Float,y1:Float,x2:Float,y2:Float,width:Float,color:Int){};override fun glassRect(rect:UiRect,radius:Float,tint:Int){}
    override fun image(image:UiImage,rect:UiRect,tint:Int){images++};override fun image(image:UiImage,rect:UiRect,tint:Int,source:UiRect,cornerRadius:Float){images++}
    override fun text(text:String,x:Float,y:Float,style:UiTextStyle,color:Int){texts+=text}
}
