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
    internal var images: (Emoji) -> UiImage? = { null }
    override val layoutVersion: Any? get() = base.layoutVersion to images
    override fun editingLayout(text:String,style:UiTextStyle,width:Float?,singleLine:Boolean):UiTextLayout? =
        editingLayout(text,style,width,singleLine,com.mcal.text.TextLayoutOptions())
    override fun editingLayout(text:String,style:UiTextStyle,width:Float?,singleLine:Boolean,options:com.mcal.text.TextLayoutOptions):UiTextLayout? {
        val replacements=runs(text).filterIsInstance<EmojiRun.Glyph>().mapNotNull { run ->
            images(run.emoji)?.let { image -> run to image }
        }
        if(replacements.isEmpty())return base.editingLayout(text,style,width,singleLine,options)
        val attachments=options.attachments+replacements.map { (run,_) -> com.mcal.text.TextInlineAttachment(run.start,run.end,size(style),size(style)) }
        val sorted=attachments.sortedBy { it.start }
        val layout=base.editingLayout(text,style,width,singleLine,options.copy(attachments=sorted)) ?: return null
        val byRange=replacements.associate { (run,image) -> (run.start to run.end) to image }
        return object:UiTextLayout by layout {
            override val inlineImages:List<UiInlineImage> = layout.attachments.mapNotNull { placement ->
                byRange[placement.start to placement.end]?.let { UiInlineImage(placement,it) }
            }
        }
    }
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
