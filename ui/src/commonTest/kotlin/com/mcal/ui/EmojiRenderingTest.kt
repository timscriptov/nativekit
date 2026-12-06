package com.mcal.ui

import com.mcal.emoji.EmojiCatalog
import com.mcal.ui.geometry.UiRect
import com.mcal.ui.render.*
import com.mcal.ui.text.UiTextEditor
import com.mcal.ui.theme.UiTextStyle
import com.mcal.ui.widget.UiImage
import kotlin.test.*

class EmojiRenderingTest {
    @Test fun colorGlyphUsesTheSameAdvanceForTextAndCaret(){
        val style=UiTextStyle(size=20f,lineHeight=28f)
        val text=UiEmojiText(UiTextMeasurer{value,_->value.length*10f})
        val canvas=RecordingCanvas();val glyph=assertNotNull(EmojiCatalog.find("❤️"))
        text.canvas(canvas){UiImage("emoji/${it.id}",it.asset.width,it.asset.height)}.text("A❤️B",3f,4f,style,-1)
        assertEquals(42.4f,text.width("A❤️B",style),.001f)
        assertEquals(22.4f,text.width("A❤️",style)-text.width("A",style),.001f)
        assertEquals(listOf("A","B"),canvas.texts.map{it.first})
        assertEquals(13f,canvas.images.single().second.x,.001f)
        assertEquals(35.4f,canvas.texts.last().second,.001f)
        assertEquals("emoji/${glyph.id}",canvas.images.single().first.source)
    }
    @Test fun corruptUtf16DoesNotCrashTheRenderOrMeasurementPath(){
        val text=UiEmojiText(UiTextMeasurer{value,_->value.length*10f});val style=UiTextStyle(size=16f,lineHeight=20f)
        assertEquals(30f,text.width("a\uD83Db",style));text.canvas(RecordingCanvas()){null}.text("a\uD83Db",0f,0f,style,-1)
    }
    @Test fun oneBackspaceDeletesAWholeFamilyAndKeepsTheNextLetter(){
        val editor=UiTextEditor("a👨‍👩‍👧‍👦b");editor.select(editor.text.length-1,editor.text.length-1);editor.delete(true)
        assertEquals("ab",editor.text);assertEquals(1,editor.caret)
    }
}
private class RecordingCanvas:UiCanvas {
    val images=mutableListOf<Pair<UiImage,UiRect>>();val texts=mutableListOf<Pair<String,Float>>()
    override fun pushClip(rect:UiRect){};override fun popClip(){}
    override fun roundRect(rect:UiRect,radius:Float,color:Int){};override fun strokeRoundRect(rect:UiRect,radius:Float,width:Float,color:Int){}
    override fun line(x1:Float,y1:Float,x2:Float,y2:Float,width:Float,color:Int){};override fun glassRect(rect:UiRect,radius:Float,tint:Int){}
    override fun image(image:UiImage,rect:UiRect,tint:Int){images+=image to rect}
    override fun image(image:UiImage,rect:UiRect,tint:Int,source:UiRect,cornerRadius:Float){images+=image to rect}
    override fun text(text:String,x:Float,y:Float,style:UiTextStyle,color:Int){texts+=text to x}
}
