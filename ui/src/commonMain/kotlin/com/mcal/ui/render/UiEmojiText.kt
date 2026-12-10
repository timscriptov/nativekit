package com.mcal.ui.render

import com.mcal.emoji.*
import com.mcal.ui.geometry.UiRect
import com.mcal.ui.theme.UiTextStyle
import com.mcal.ui.widget.UiImage

/** Same advances for layout, input hit-testing, caret placement and rendered color glyphs. */
internal class UiEmojiText(private val base: UiTextMeasurer):UiTextMeasurer {
    private val cache=LinkedHashMap<String,List<EmojiRun>>()
    private fun runs(text:String):List<EmojiRun>{
        if(text.none{it.code>=0x2000})return emptyList()
        return cache[text] ?: runCatching{EmojiCatalog.runs(text)}.getOrDefault(emptyList()).also{
            if(text.length<=4096){if(cache.size>=192)cache.remove(cache.keys.first());cache[text]=it}
        }
    }
    private fun size(style:UiTextStyle)=style.size*1.12f
    override fun width(text:String,style:UiTextStyle):Float {
        val parts=runs(text);if(parts.none{it is EmojiRun.Glyph})return base.width(text,style)
        return parts.sumOf{when(it){is EmojiRun.Text->base.width(it.value,style).toDouble();is EmojiRun.Glyph->size(style).toDouble()}}.toFloat()
    }
    override val layoutVersion: Any? get() = base.layoutVersion
    override fun editingLayout(text:String,style:UiTextStyle,width:Float?,singleLine:Boolean):UiTextLayout? = base.editingLayout(text,style,width,singleLine)
    override fun inkBounds(text:String,style:UiTextStyle):UiRect?=if(runs(text).any{it is EmojiRun.Glyph})null else base.inkBounds(text,style)
    fun canvas(delegate:UiCanvas,images:(Emoji)->UiImage?):UiCanvas=object:UiCanvas by delegate {
        override fun textLayout(layout:UiTextLayout,x:Float,y:Float,color:Int) = delegate.textLayout(layout,x,y,color)
        override fun text(text:String,x:Float,y:Float,style:UiTextStyle,color:Int){
            val parts=runs(text);if(parts.none{it is EmojiRun.Glyph}){delegate.text(text,x,y,style,color);return}
            var at=x
            for(part in parts)when(part){
                is EmojiRun.Text->{delegate.text(part.value,at,y,style,color);at+=base.width(part.value,style)}
                is EmojiRun.Glyph->{val side=size(style);val image=images(part.emoji)
                    if(image!=null)delegate.image(image,UiRect(at,y+(style.lineHeight-side)/2,side,side),-1)
                    else delegate.text(part.emoji.unicode,at,y,style,color)
                    at+=side
                }
            }
        }
    }
}
