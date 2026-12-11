package com.mcal.text

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

public enum class TextWrap { None, WordOrGlyph, Glyph }
public enum class CaretAffinity { Before, After }
public enum class GlyphFormat { Coverage8, Rgba8 }
public data class TextStyle(
    public val size:Float=16f,public val lineHeight:Float=size*1.25f,public val scale:Float=1f,
    public val family:String="sans",public val weight:Int=400,public val italic:Boolean=false,
    public val width:Float?=null,public val wrap:TextWrap=TextWrap.None,
)
public data class TextMetrics(public val width:Float,public val height:Float,public val lineCount:Int,public val glyphCount:Int,public val utf16Length:Int)
public data class TextRect(public val x:Float,public val y:Float,public val width:Float,public val height:Float)
public data class TextCaret(public val offset:Int,public val affinity:CaretAffinity,public val x:Float,public val y:Float,public val height:Float)
/** Keys belong to one engine and remain valid until that engine closes. */
public class GlyphKey internal constructor(internal val owner:Any,internal val token:ULong) {
    override fun equals(other:Any?):Boolean=other is GlyphKey && other.owner===owner && other.token==token
    override fun hashCode():Int=31*owner.hashCode()+token.hashCode()
}
/** Positions are logical pixels relative to the layout's top-left. y is the glyph baseline. */
public data class TextGlyph(public val key:GlyphKey,public val x:Float,public val y:Float,public val start:Int,public val end:Int)
/** Pixel buffers are owned straight-alpha copies. Bearings and dimensions are physical pixels. */
public class GlyphBitmap(public val width:Int,public val height:Int,public val left:Int,public val top:Int,public val format:GlyphFormat,public val pixels:ByteArray)
public class TextBitmap(public val width:Int,public val height:Int,public val left:Int,public val top:Int,public val rgba:ByteArray)
public interface TextLayout:AutoCloseable {
    public val text:String
    public val style:TextStyle
    public val metrics:TextMetrics
    public val glyphs:List<TextGlyph>
    public val attachments:List<TextPlacedAttachment> get()=emptyList()
    public val graphemeBoundaries:List<Int>
    public fun caret(offset:Int,affinity:CaretAffinity=CaretAffinity.After):TextCaret
    public fun hit(x:Float,y:Float):TextCaret
    public fun selection(start:Int,end:Int):List<TextRect>
}
/** Register fonts before creating layouts. Layout/cursor/selection offsets use UTF-16 code units. */
public interface TextEngine:AutoCloseable {
    public fun addFont(bytes:ByteArray)
    public fun layout(text:String,style:TextStyle=TextStyle()):TextLayout
    public fun layout(text:String,style:TextStyle,options:TextLayoutOptions):TextLayout {
        if(options.isEmpty)return layout(text,style)
        throw TextEngineException(-7,"Attributed/attachment text layout is unavailable in this engine")
    }
    public fun glyph(key:GlyphKey):GlyphBitmap
    public fun raster(layout:TextLayout,color:Int=0xff000000.toInt(),padding:Int=0):TextBitmap
    public companion object {
        /** Load an owned engine on its calling thread, with explicit font bytes on every host. */
        public suspend fun open(fonts:List<ByteArray>,locale:String="en"):TextEngine {
            return TextRuntime.open().use { runtime ->
                currentCoroutineContext().ensureActive()
                val engine=runtime.create(fonts,locale)
                try { currentCoroutineContext().ensureActive();engine }
                catch(error:Throwable){try{engine.close()}catch(cleanup:Throwable){if(cleanup!==error)error.addSuppressed(cleanup)};throw error}
            }
        }
    }
}
public class TextEngineException(public val status:Int,message:String,cause:Throwable?=null):IllegalStateException(message,cause)
