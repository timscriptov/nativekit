package com.mcal.text

import kotlinx.coroutines.CancellationException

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
/** Pixel buffers are straight-alpha, immutable to callers. Bearings and dimensions are physical pixels. */
public class GlyphBitmap(public val width:Int,public val height:Int,public val left:Int,public val top:Int,public val format:GlyphFormat,public val pixels:ByteArray)
public class TextBitmap(public val width:Int,public val height:Int,public val left:Int,public val top:Int,public val rgba:ByteArray)
public interface TextLayout:AutoCloseable {
    public val text:String
    public val style:TextStyle
    public val metrics:TextMetrics
    public val glyphs:List<TextGlyph>
    public val graphemeBoundaries:List<Int>
    public fun caret(offset:Int,affinity:CaretAffinity=CaretAffinity.After):TextCaret
    public fun hit(x:Float,y:Float):TextCaret
    public fun selection(start:Int,end:Int):List<TextRect>
}
/** Register fonts before creating layouts. Layout/cursor/selection offsets use UTF-16 code units. */
public interface TextEngine:AutoCloseable {
    public fun addFont(bytes:ByteArray)
    public fun layout(text:String,style:TextStyle=TextStyle()):TextLayout
    public fun glyph(key:GlyphKey):GlyphBitmap
    public fun raster(layout:TextLayout,color:Int=0xff000000.toInt(),padding:Int=0):TextBitmap
    public companion object {
        /** Load an owned engine on its calling thread, with explicit font bytes on every host. */
        public suspend fun open(fonts:List<ByteArray>,locale:String="en"):TextEngine {
            require(locale.encodeToByteArray(throwOnInvalidSequence=true).size<=64) { "Locale is too long" }
            require(fonts.all { it.isNotEmpty() && it.size<=32*1024*1024 }) { "Invalid font byte count" }
            return try { platformTextEngine(fonts,locale) }
            catch(error:CancellationException){throw error}
            catch(error:TextEngineException){throw error}
            catch(error:Throwable){throw TextEngineException(-1,error.message ?: "Cannot open text engine",error)}
        }
    }
}
internal expect suspend fun platformTextEngine(fonts:List<ByteArray>,locale:String):TextEngine
public class TextEngineException(public val status:Int,message:String,cause:Throwable?=null):IllegalStateException(message,cause)
