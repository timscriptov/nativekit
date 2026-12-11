@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.text

import kotlinx.cinterop.*

private typealias Create=CFunction<(CPointer<ByteVar>?,ULong,CPointer<ULongVar>)->Int>
private typealias Destroy=CFunction<(ULong)->Int>
private typealias AddFont=CFunction<(ULong,CPointer<ByteVar>,ULong,CPointer<UIntVar>)->Int>
private typealias Layout=CFunction<(ULong,CPointer<ByteVar>?,ULong,CPointer<ByteVar>?,ULong,COpaquePointer,CPointer<ULongVar>)->Int>
private typealias LayoutOptions=CFunction<(ULong,CPointer<ByteVar>?,ULong,CPointer<ByteVar>?,ULong,COpaquePointer,CPointer<ByteVar>?,ULong,CPointer<ULongVar>)->Int>
private typealias Release=CFunction<(ULong,ULong)->Int>
private typealias Metrics=CFunction<(ULong,ULong,COpaquePointer)->Int>
private typealias Records=CFunction<(ULong,ULong,COpaquePointer?,ULong,CPointer<ULongVar>)->Int>
private typealias Caret=CFunction<(ULong,ULong,UInt,UInt,COpaquePointer)->Int>
private typealias Hit=CFunction<(ULong,ULong,Float,Float,COpaquePointer)->Int>
private typealias Selection=CFunction<(ULong,ULong,UInt,UInt,COpaquePointer?,ULong,CPointer<ULongVar>)->Int>
private typealias Glyph=CFunction<(ULong,ULong,COpaquePointer,CPointer<ByteVar>?,ULong)->Int>
private typealias Raster=CFunction<(ULong,ULong,UInt,UInt,COpaquePointer,CPointer<ByteVar>?,ULong)->Int>
private class Api(val library:TextLibrary) {
 val version=library.symbol("nk_text_abi_version").reinterpret<CFunction<()->UInt>>()
 val error=library.symbol("nk_text_last_error").reinterpret<CFunction<()->CPointer<ByteVar>?>>()
 val create=library.symbol("nk_text_create").reinterpret<Create>()
 val destroy=library.symbol("nk_text_destroy").reinterpret<Destroy>()
 val addFont=library.symbol("nk_text_add_font").reinterpret<AddFont>()
 val layout=library.symbol("nk_text_layout").reinterpret<Layout>()
 val layoutOptions by lazy { runCatching { library.symbol("nk_text_layout_options").reinterpret<LayoutOptions>() }.getOrNull() }
 val attachments by lazy { runCatching { library.symbol("nk_text_attachments").reinterpret<Records>() }.getOrNull() }
 val release=library.symbol("nk_text_layout_destroy").reinterpret<Release>()
 val metrics=library.symbol("nk_text_metrics").reinterpret<Metrics>()
 val glyphs=library.symbol("nk_text_glyphs").reinterpret<Records>()
 val boundaries=library.symbol("nk_text_boundaries").reinterpret<Records>()
 val caret=library.symbol("nk_text_caret").reinterpret<Caret>()
 val hit=library.symbol("nk_text_hit").reinterpret<Hit>()
 val selection=library.symbol("nk_text_selection").reinterpret<Selection>()
 val glyph=library.symbol("nk_text_glyph").reinterpret<Glyph>()
 val raster=library.symbol("nk_text_raster").reinterpret<Raster>()
 fun failure(status:Int)=TextEngineException(status,error()?.toKString() ?: "Text operation failed ($status)")
 fun check(status:Int){if(status!=0)throw failure(status)}
}
/** CPU-only font engine; no GPU context, JVM or platform font scanner is needed. Owner-thread API. */
public class NativeTextEngine private constructor(private val api:Api,private val handle:ULong):TextEngine {
 private var closed=false
 private val layouts=mutableSetOf<NativeLayout>()
 private fun alive(){check(!closed){"Text engine is closed"}}
 override fun addFont(bytes:ByteArray)=memScoped {
  alive();require(bytes.isNotEmpty());val faces=alloc<UIntVar>()
  bytes.usePinned{api.check(api.addFont(handle,it.addressOf(0),bytes.size.toULong(),faces.ptr))}
 }
 override fun layout(text:String,style:TextStyle):TextLayout=layout(text,style,TextLayoutOptions())
 override fun layout(text:String,style:TextStyle,options:TextLayoutOptions):TextLayout=memScoped {
  alive()
  val raw=allocArray<FloatVar>(8);raw[0]=style.size;raw[1]=style.lineHeight;raw[2]=style.scale;raw[3]=style.width ?: 0f
  val flags=raw.reinterpret<UIntVar>();flags[4]=style.weight.toUInt();flags[5]=if(style.italic)1u else 0u;flags[6]=style.wrap.ordinal.toUInt();flags[7]=0u
  val data=text.encodeToByteArray(throwOnInvalidSequence=true);val family=style.family.encodeToByteArray(throwOnInvalidSequence=true);val out=alloc<ULongVar>();out.value=0u
  data.usePinned{value->family.usePinned{name->
   if(options.isEmpty)api.check(api.layout(handle,if(data.isEmpty())null else value.addressOf(0),data.size.toULong(),if(family.isEmpty())null else name.addressOf(0),family.size.toULong(),raw,out.ptr))
   else {
    val operation=api.layoutOptions ?: throw TextEngineException(-7,"Native text runtime has no attributed/attachment layout capability")
    if(options.attachments.isNotEmpty()&&api.attachments==null)throw TextEngineException(-7,"Native text runtime has no attachment query capability")
    val encoded=options.encode();encoded.usePinned{bytes->api.check(operation(handle,if(data.isEmpty())null else value.addressOf(0),data.size.toULong(),if(family.isEmpty())null else name.addressOf(0),family.size.toULong(),raw,bytes.addressOf(0),encoded.size.toULong(),out.ptr))}
   }
  }}
  val id=out.value
  try {
   val info=allocArray<UIntVar>(6);api.check(api.metrics(handle,id,info));val f=info.reinterpret<FloatVar>()
   val metrics=TextMetrics(f[0],f[1],info[2].toInt(),info[3].toInt(),info[4].toInt())
   NativeLayout(text,style,metrics,info[5].toInt(),id,options.attachments.isNotEmpty()).also{layouts+=it}
  }catch(error:Throwable){try{api.check(api.release(handle,id))}catch(cleanup:Throwable){error.addSuppressed(cleanup)};throw error}
 }
 override fun glyph(key:GlyphKey):GlyphBitmap=memScoped {
  alive();require(key.owner===this@NativeTextEngine){"Glyph belongs to another font engine"}
  val info=allocArray<UIntVar>(6);api.check(api.glyph(handle,key.token,info,null,0u))
  val pixels=ByteArray(info[5].toInt())
  if(pixels.isNotEmpty())pixels.usePinned{api.check(api.glyph(handle,key.token,info,it.addressOf(0),pixels.size.toULong()))}
  GlyphBitmap(info[0].toInt(),info[1].toInt(),info.reinterpret<IntVar>()[2],info.reinterpret<IntVar>()[3],if(info[4]==0u)GlyphFormat.Coverage8 else GlyphFormat.Rgba8,pixels)
 }
 override fun raster(layout:TextLayout,color:Int,padding:Int):TextBitmap=memScoped {
  alive();val value=owned(layout);require(padding>=0)
  val info=allocArray<UIntVar>(5);api.check(api.raster(handle,value.id,color.toUInt(),padding.toUInt(),info,null,0u))
  val pixels=ByteArray(info[4].toInt());pixels.usePinned{api.check(api.raster(handle,value.id,color.toUInt(),padding.toUInt(),info,it.addressOf(0),pixels.size.toULong()))}
  TextBitmap(info[0].toInt(),info[1].toInt(),info.reinterpret<IntVar>()[2],info.reinterpret<IntVar>()[3],pixels)
 }
 private fun owned(value:TextLayout):NativeLayout {require(value is NativeTextEngine.NativeLayout && value.owner===this){"Layout belongs to another font engine"};value.live();return value}
 override fun close(){
  if(closed)return
  val status=api.destroy(handle);val error=if(status==0)null else api.failure(status)
  if(status != -3){closed=true;layouts.forEach{it.discard()};layouts.clear();try{api.library.close()}catch(cleanup:Throwable){if(error==null)throw cleanup else error.addSuppressed(cleanup)}}
  error?.let{throw it}
 }
 private inner class NativeLayout(override val text:String,override val style:TextStyle,override val metrics:TextMetrics,private val boundaryCount:Int,val id:ULong,private val hasAttachments:Boolean):TextLayout {
  val owner:NativeTextEngine get()=this@NativeTextEngine
  private var disposed=false
  private var glyphCache:List<TextGlyph>?=null;private var boundaryCache:List<Int>?=null
  fun live(){alive();check(!disposed){"Text layout is closed"}}
  fun discard(){disposed=true;glyphCache=null;boundaryCache=null}
  override val attachments:List<TextPlacedAttachment> get()=memScoped {
   live();if(!hasAttachments)return@memScoped emptyList()
   val operation=api.attachments ?: throw TextEngineException(-7,"Attachment query unavailable")
   val count=alloc<ULongVar>();api.check(operation(handle,id,null,0u,count.ptr));require(count.value<=2048uL)
   val total=count.value.toInt();val records=allocArray<UIntVar>(total*8)
   api.check(operation(handle,id,records,total.toULong(),count.ptr));check(count.value==total.toULong())
   List(total){index->val p=(records+index*8)!!;val f=p.reinterpret<FloatVar>();TextPlacedAttachment(p[0].toInt(),p[1].toInt(),p[2].toInt(),TextRect(f[4],f[5],f[6],f[7]))}
  }
  override val glyphs:List<TextGlyph> get(){
   live();return glyphCache ?: memScoped {
    val records=allocArray<ULongVar>(metrics.glyphCount*3);val count=alloc<ULongVar>()
    api.check(api.glyphs(handle,id,records,metrics.glyphCount.toULong(),count.ptr));check(count.value==metrics.glyphCount.toULong())
    List(metrics.glyphCount){index->val p=(records+index*3)!!;val f=p.reinterpret<FloatVar>();val u=p.reinterpret<UIntVar>();TextGlyph(GlyphKey(owner,p[0]),f[2],f[3],u[4].toInt(),u[5].toInt())}
   }.also{glyphCache=it}
  }
  override val graphemeBoundaries:List<Int> get(){
   live();return boundaryCache ?: memScoped {
    val values=allocArray<UIntVar>(boundaryCount);val count=alloc<ULongVar>()
    api.check(api.boundaries(handle,id,values,boundaryCount.toULong(),count.ptr));check(count.value==boundaryCount.toULong());List(boundaryCount){values[it].toInt()}
   }.also{boundaryCache=it}
  }
  override fun caret(offset:Int,affinity:CaretAffinity):TextCaret=memScoped {
   live();require(offset>=0);val out=allocArray<UIntVar>(5);api.check(api.caret(handle,id,offset.toUInt(),affinity.ordinal.toUInt(),out));decodeCaret(out)
  }
  override fun hit(x:Float,y:Float):TextCaret=memScoped {live();val out=allocArray<UIntVar>(5);api.check(api.hit(handle,id,x,y,out));decodeCaret(out)}
  override fun selection(start:Int,end:Int):List<TextRect> = memScoped {
   live();require(start>=0 && end>=0);val count=alloc<ULongVar>();api.check(api.selection(handle,id,start.toUInt(),end.toUInt(),null,0u,count.ptr))
   if(count.value==0uL)return@memScoped emptyList()
   val total=count.value.toInt();val records=allocArray<FloatVar>(total*4);api.check(api.selection(handle,id,start.toUInt(),end.toUInt(),records,total.toULong(),count.ptr));check(count.value==total.toULong())
   List(total){i->TextRect(records[i*4],records[i*4+1],records[i*4+2],records[i*4+3])}
  }
  override fun close(){if(disposed)return;if(!closed)api.check(api.release(handle,id));discard();layouts.remove(this)}
 }
 public companion object {
  public fun open(fonts:List<ByteArray>,locale:String="en",libraryPath:String?=null):NativeTextEngine {
   return withLibrary(openTextLibrary(libraryPath),fonts,locale)
  }
  internal fun validateLibrary(library:TextLibrary){check(Api(library).version()==1u){"Unsupported text ABI"}}
  internal fun withLibrary(library:TextLibrary,fonts:List<ByteArray>,locale:String):NativeTextEngine {
   check(sizeOf<COpaquePointerVar>()==8L){"NativeKit currently targets 64-bit native platforms"}
   var api:Api?=null;var handle=0uL
   try {
    val calls=Api(library);api=calls;check(calls.version()==1u){"Unsupported text ABI"}
    handle=memScoped{val out=alloc<ULongVar>();out.value=0u;val bytes=locale.encodeToByteArray();bytes.usePinned{calls.check(calls.create(if(bytes.isEmpty())null else it.addressOf(0),bytes.size.toULong(),out.ptr))};out.value}
    val engine=NativeTextEngine(calls,handle);fonts.forEach(engine::addFont);return engine
   }catch(error:Throwable){if(handle!=0uL)try{api!!.check(api.destroy(handle))}catch(cleanup:Throwable){error.addSuppressed(cleanup)};try{library.close()}catch(cleanup:Throwable){error.addSuppressed(cleanup)};throw error}
  }
 }
}
private fun decodeCaret(p:CPointer<UIntVar>):TextCaret {val f=p.reinterpret<FloatVar>();return TextCaret(p[0].toInt(),CaretAffinity.entries[p[1].toInt()],f[2],f[3],f[4])}
