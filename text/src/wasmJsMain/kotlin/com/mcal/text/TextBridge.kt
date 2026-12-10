@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.text

import kotlin.js.*
import org.khronos.webgl.*

internal external interface TextReply:JsAny {
    val status:Int;val message:String;val low:Int;val high:Int
    val metrics:TextMetricsValue?;val caret:TextCaretValue?;val bitmap:TextBitmapValue?
    val integers:Int32Array;val positions:Float32Array;val bytes:Int8Array
}
internal external interface TextMetricsValue:JsAny {
    val width:Float;val height:Float;val lineCount:Int;val glyphCount:Int;val utf16Length:Int;val boundaryCount:Int
}
internal external interface TextCaretValue:JsAny { val offset:Int;val affinity:Int;val x:Float;val y:Float;val height:Float }
internal external interface TextBitmapValue:JsAny { val width:Int;val height:Int;val left:Int;val top:Int;val format:Int }
internal external interface TextBridge:JsAny {
    fun addFont(bytes:Int8Array):TextReply
    fun layout(text:Int8Array,family:Int8Array,style:JsArray<JsNumber>):TextReply
    fun layoutOptions(text:Int8Array,family:Int8Array,style:JsArray<JsNumber>,options:Int8Array):TextReply
    fun attachments(low:Int,high:Int):TextReply
    fun glyphs(low:Int,high:Int):TextReply
    fun boundaries(low:Int,high:Int):TextReply
    fun caret(low:Int,high:Int,offset:Int,affinity:Int):TextReply
    fun hit(low:Int,high:Int,x:Float,y:Float):TextReply
    fun selection(low:Int,high:Int,start:Int,end:Int):TextReply
    fun glyph(low:Int,high:Int):TextReply
    fun raster(low:Int,high:Int,color:Int,padding:Int):TextReply
    fun release(low:Int,high:Int):TextReply
    fun close():TextReply
}
internal external interface TextCreateReply:JsAny { val status:Int;val message:String;val bridge:TextBridge? }
internal external interface TextRuntimeBridge:JsAny { fun create(locale:String):TextCreateReply;fun close() }
internal external interface TextModule:JsAny { fun openTextRuntime():Promise<TextRuntimeBridge> }
internal fun importTextModule(path:String):Promise<TextModule> = js("""{
    return (async () => {
        let base=globalThis.document?.baseURI || globalThis.location?.href;
        if(!base && globalThis.process?.versions?.node){
            const {pathToFileURL}=await import(/* webpackIgnore: true */ 'node:url');
            base=pathToFileURL(globalThis.process.cwd()+'/').href;
        }
        return import(/* webpackIgnore: true */ new URL(path,base || 'file:///').href);
    })();
}""")
internal fun closeLateRuntime(pending:Promise<TextRuntimeBridge>):Unit=js("{pending.then(value=>value.close(),()=>{}).catch(()=>{});}")
internal fun checkText(reply:TextReply):TextReply {if(reply.status!=0)throw TextEngineException(reply.status,reply.message);return reply}
internal fun textStyle(size:Float,lineHeight:Float,scale:Float,width:Float,weight:Int,italic:Int,wrap:Int):JsArray<JsNumber> =
    js("[size,lineHeight,scale,width,weight,italic,wrap]")

internal fun supportsTextOptions(bridge:TextBridge):Boolean=js("typeof bridge.layoutOptions === 'function' && typeof bridge.attachments === 'function'")
