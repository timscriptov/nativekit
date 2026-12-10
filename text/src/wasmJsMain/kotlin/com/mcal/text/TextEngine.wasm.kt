@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.text

import kotlinx.coroutines.*
import org.khronos.webgl.*

internal actual suspend fun platformTextRuntime():TextRuntime {
    val module=importTextModule("nativekit/text/nativekit-text.mjs").await()
    val pending=module.openTextRuntime()
    val bridge=try{pending.await()}catch(error:CancellationException){closeLateRuntime(pending);throw error}
    return WasmTextRuntime(bridge)
}
private class WasmTextRuntime(private var bridge:TextRuntimeBridge?):TextRuntime() {
    override fun createEngine(fonts:List<ByteArray>,locale:String):TextEngine {
        val factory=checkNotNull(bridge){"Text runtime is closed"}
        val reply=factory.create(locale)
        if(reply.status!=0)throw TextEngineException(reply.status,reply.message)
        val engine=WasmTextEngine(checkNotNull(reply.bridge))
        try { fonts.forEach(engine::addFont);return engine }
        catch(error:Throwable){try{engine.close()}catch(cleanup:Throwable){if(cleanup!==error)error.addSuppressed(cleanup)};throw error}
    }
    override fun close(){val old=bridge ?: return;bridge=null;old.close()}
}

internal class WasmTextEngine(private var bridge:TextBridge?):TextEngine {
    private val layouts=mutableSetOf<WasmLayout>()
    private fun alive():TextBridge=checkNotNull(bridge){"Text engine is closed"}
    override fun addFont(bytes:ByteArray){val calls=alive();require(bytes.isNotEmpty());checkText(calls.addFont(bytes.toInt8Array()))}
    override fun layout(text:String,style:TextStyle):TextLayout=layout(text,style,TextLayoutOptions())
    override fun layout(text:String,style:TextStyle,options:TextLayoutOptions):TextLayout {
        val calls=alive()
        val input=text.encodeToByteArray(throwOnInvalidSequence=true).toInt8Array()
        val family=style.family.encodeToByteArray(throwOnInvalidSequence=true).toInt8Array()
        val format=textStyle(style.size,style.lineHeight,style.scale,style.width ?: 0f,style.weight,if(style.italic)1 else 0,style.wrap.ordinal)
        if(!options.isEmpty&&!supportsTextOptions(calls))throw TextEngineException(-7,"Wasm text runtime has no attributed/attachment layout capability")
        val reply=checkText(if(options.isEmpty)calls.layout(input,family,format)else calls.layoutOptions(input,family,format,options.encode().toInt8Array()))
        try {
            val info=checkNotNull(reply.metrics)
            val metrics=TextMetrics(info.width,info.height,info.lineCount,info.glyphCount,info.utf16Length)
            return WasmLayout(text,style,metrics,info.boundaryCount,reply.low,reply.high,options.attachments.isNotEmpty()).also{layouts+=it}
        }catch(error:Throwable){
            try{checkText(calls.release(reply.low,reply.high))}catch(cleanup:Throwable){if(cleanup!==error)error.addSuppressed(cleanup)}
            throw error
        }
    }
    override fun glyph(key:GlyphKey):GlyphBitmap {
        val calls=alive();require(key.owner===this){"Glyph belongs to another font engine"}
        val reply=checkText(calls.glyph(key.token.toInt(),(key.token shr 32).toInt()))
        val info=checkNotNull(reply.bitmap)
        return GlyphBitmap(info.width,info.height,info.left,info.top,if(info.format==0)GlyphFormat.Coverage8 else GlyphFormat.Rgba8,reply.bytes.toByteArray())
    }
    override fun raster(layout:TextLayout,color:Int,padding:Int):TextBitmap {
        val calls=alive();require(layout is WasmTextEngine.WasmLayout && layout.owner===this){"Layout belongs to another font engine"}
        layout.live();require(padding>=0)
        val reply=checkText(calls.raster(layout.low,layout.high,color,padding));val info=checkNotNull(reply.bitmap)
        return TextBitmap(info.width,info.height,info.left,info.top,reply.bytes.toByteArray())
    }
    override fun close(){
        val calls=bridge ?: return
        try{checkText(calls.close())}finally{bridge=null;layouts.forEach{it.discard()};layouts.clear()}
    }
    private inner class WasmLayout(override val text:String,override val style:TextStyle,override val metrics:TextMetrics,
        private val boundaryCount:Int,val low:Int,val high:Int,private val hasAttachments:Boolean):TextLayout {
        val owner:WasmTextEngine get()=this@WasmTextEngine
        private var disposed=false
        private var glyphCache:List<TextGlyph>?=null
        private var boundaryCache:List<Int>?=null
        fun live(){alive();check(!disposed){"Text layout is closed"}}
        fun discard(){disposed=true;glyphCache=null;boundaryCache=null}
        override val attachments:List<TextPlacedAttachment> get(){
            live();if(!hasAttachments)return emptyList()
            val reply=checkText(alive().attachments(low,high));val ints=reply.integers.toIntArray();val positions=reply.positions.toFloatArray()
            check(ints.size%3==0&&ints.size/3<=2048&&positions.size==ints.size/3*4)
            return List(ints.size/3){i->TextPlacedAttachment(ints[i*3],ints[i*3+1],ints[i*3+2],TextRect(positions[i*4],positions[i*4+1],positions[i*4+2],positions[i*4+3]))}
        }
        override val glyphs:List<TextGlyph> get(){
            live();return glyphCache ?: run{
                val reply=checkText(alive().glyphs(low,high));check(reply.integers.length==metrics.glyphCount*4 && reply.positions.length==metrics.glyphCount*2)
                val integers=reply.integers.toIntArray();val positions=reply.positions.toFloatArray()
                List(metrics.glyphCount){i->
                    val token=integers[i*4].toUInt().toULong() or (integers[i*4+1].toUInt().toULong() shl 32)
                    TextGlyph(GlyphKey(owner,token),positions[i*2],positions[i*2+1],integers[i*4+2],integers[i*4+3])
                }
            }.also{glyphCache=it}
        }
        override val graphemeBoundaries:List<Int> get(){
            live();return boundaryCache ?: run{
                val reply=checkText(alive().boundaries(low,high));check(reply.integers.length==boundaryCount)
                reply.integers.toIntArray().toList()
            }.also{boundaryCache=it}
        }
        override fun caret(offset:Int,affinity:CaretAffinity):TextCaret {
            live();require(offset>=0);return decodeCaret(checkText(alive().caret(low,high,offset,affinity.ordinal)))
        }
        override fun hit(x:Float,y:Float):TextCaret {live();return decodeCaret(checkText(alive().hit(low,high,x,y)))}
        override fun selection(start:Int,end:Int):List<TextRect> {
            live();require(start>=0 && end>=0)
            val values=checkText(alive().selection(low,high,start,end)).positions.toFloatArray();check(values.size%4==0)
            return List(values.size/4){i->TextRect(values[i*4],values[i*4+1],values[i*4+2],values[i*4+3])}
        }
        override fun close(){
            if(disposed)return
            bridge?.let{checkText(it.release(low,high))}
            discard();layouts.remove(this)
        }
    }
}
private fun decodeCaret(reply:TextReply):TextCaret {
    val value=checkNotNull(reply.caret);check(value.affinity in 0..1)
    return TextCaret(value.offset,CaretAffinity.entries[value.affinity],value.x,value.y,value.height)
}
