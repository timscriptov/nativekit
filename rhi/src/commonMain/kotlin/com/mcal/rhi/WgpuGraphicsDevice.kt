package com.mcal.rhi

import com.mcal.text.*
import kotlin.math.*

/** Owns its kernel. The injected text engine belongs to the surrounding font/window scope. */
public class WgpuGraphicsDevice(private val kernel:WgpuKernel,private val text:TextEngine,private val textCacheLimit:Int=512,private val imageCacheLimit:Int=128,private val imageBytesLimit:Long=64L*1024*1024,private val atlasBytesLimit:Long=16L*1024*1024):GraphicsDevice, GraphicsDiagnostics {
 override val capabilities:Capabilities=kernel.capabilities.let{Capabilities(when(it.backend){WgpuBackend.Vulkan->Backend.VULKAN;WgpuBackend.Metal->Backend.METAL;WgpuBackend.DirectX12->Backend.DIRECTX12;WgpuBackend.OpenGL->Backend.OPENGL;WgpuBackend.WebGPU->Backend.WEBGPU;WgpuBackend.WebGL2->Backend.WEBGL2;WgpuBackend.Canvas2D->Backend.CANVAS2D;WgpuBackend.Auto->error("Kernel must report its actual backend")},it.renderer,it.hardwareAccelerated,it.maxTextureSize)}
 private var width=1;private var height=1;private var scale=1f;private var closed=false;private var frameOpen=false;private var frame=0L;private var nextImage=1uL;private var clear=0
 private val commands=ArrayList<DrawCommand>()
 private data class TextKey(val text:String,val style:TextStyle)
 private val layouts=linkedMapOf<TextKey,TextLayout>()
 private data class Image(val id:ULong,var serial:Long,var width:Int,var height:Int,var used:Long,var resource:String?=null)
 private val images=linkedMapOf<String,Image>()
 private class Page(val id:ULong,val edge:Int,val format:GlyphFormat){val pixels=ByteArray(edge*edge*if(format==GlyphFormat.Coverage8)1 else 4);var x=1;var y=1;var row=0;var dirty=false;var used=0L}
 private data class Slot(val page:Page,val x:Int,val y:Int,val width:Int,val height:Int,val left:Int,val top:Int)
 private val pages=ArrayList<Page>();private val glyphs=HashMap<GlyphKey,Slot>()
 override fun cacheDiagnostics():GraphicsCacheDiagnostics {
  alive()
  return GraphicsCacheDiagnostics(images.size,images.values.sumOf{it.width.toLong()*it.height*4},pages.size,pages.sumOf{it.pixels.size.toLong()},glyphs.size,layouts.size)
 }
 public var lastFrame:WgpuFrame=WgpuFrame.Suspended;private set
 init{require(textCacheLimit>0 && imageCacheLimit>0 && imageBytesLimit>0 && atlasBytesLimit>0)}
 private fun alive(){check(!closed){"Graphics device is closed"}}
 private fun id():ULong {check(nextImage<ULong.MAX_VALUE);return nextImage++}
 override fun resize(width:Int,height:Int,scale:Float){
  alive();check(!frameOpen);require(width>=0 && height>=0 && scale.isFinite() && scale>0)
  kernel.resize(width,height,scale)
  if(this.scale!=scale){clearText();pages.forEach{kernel.removeImage(it.id)};pages.clear();glyphs.clear()}
  this.width=width;this.height=height;this.scale=scale
 }
 override fun beginFrame(clearColor:Int):CommandBuffer {
  alive();check(!frameOpen){"Previous frame has not been presented"};frameOpen=true;frame++;clear=clearColor;commands.clear();val token=frame
  return object:CommandBuffer {
   private var pass=false
   private fun active(){check(frameOpen && frame==token && !closed){"Command buffer belongs to an inactive frame"}}
   override fun beginPass(pass:RenderPass){active();check(!this.pass);this.pass=true;commands+=DrawCommand.PushClip(pass.bounds)}
   override fun endPass(){active();check(pass);pass=false;commands+=DrawCommand.PopClip}
   override fun submit(command:DrawCommand){active();commands+=command}
  }
 }
 private fun layout(value:String,size:Float,bold:Boolean,italic:Boolean,mono:Boolean):TextLayout {
  val style=TextStyle(size=size,scale=scale,family=if(mono)"mono" else "sans",weight=if(bold)700 else 400,italic=italic)
  val key=TextKey(value,style);val old=layouts.remove(key);if(old!=null){layouts[key]=old;return old}
  return text.layout(value,style).also{layouts[key]=it;while(layouts.size>textCacheLimit){val first=layouts.keys.first();layouts.remove(first)?.close()}}
 }
 override fun measureText(text:String,size:Float,emphasized:Boolean,italic:Boolean,monospace:Boolean):Float {alive();return layout(text,size,emphasized,italic,monospace).metrics.width}
 private fun slot(key:GlyphKey,bitmap:GlyphBitmap):Slot {
  glyphs[key]?.let{it.page.used=frame;return it}
  val edge=minOf(1024,capabilities.maxTextureSize)
  require(bitmap.width+2<=edge && bitmap.height+2<=edge){"Glyph exceeds atlas dimensions"}
  var page=pages.lastOrNull{p->p.format==bitmap.format && fits(p,bitmap.width,bitmap.height)}
  if(page==null){
   val bytes=edge.toLong()*edge*if(bitmap.format==GlyphFormat.Coverage8)1 else 4
   while(pages.sumOf{it.pixels.size.toLong()}+bytes>atlasBytesLimit || pages.size>=8){
    val old=pages.filter{it.used!=frame}.minByOrNull{it.used}
     ?: throw WgpuResourceLimitException("Visible glyphs exceed the atlas budget")
    kernel.removeImage(old.id);pages.remove(old);glyphs.entries.removeAll{it.value.page===old}
   }
   page=Page(id(),edge,bitmap.format);pages+=page
  }
  if(page.x+bitmap.width+1>edge){page.x=1;page.y+=page.row+2;page.row=0}
  val slot=Slot(page,page.x,page.y,bitmap.width,bitmap.height,bitmap.left,bitmap.top)
  val channels=if(bitmap.format==GlyphFormat.Coverage8)1 else 4
  for(y in 0 until bitmap.height)bitmap.pixels.copyInto(page.pixels,((page.y+y)*edge+page.x)*channels,y*bitmap.width*channels,(y+1)*bitmap.width*channels)
  page.x+=bitmap.width+2;page.row=maxOf(page.row,bitmap.height);page.used=frame;page.dirty=true;glyphs[key]=slot
  return slot
 }
 private fun fits(p:Page,w:Int,h:Int):Boolean {val newRow=p.x+w+1>p.edge;return (if(newRow)p.y+p.row+2 else p.y)+h+1<=p.edge}
 override fun present(){
  alive();check(frameOpen){"No frame to present"}
  try {
   val output=ArrayList<WgpuQuad>();val clips=ArrayList<Rect>();clips+=Rect(0f,0f,width/scale,height/scale)
   fun visible(bounds:Rect):Boolean=bounds.intersect(clips.last()).let{it.width>0 && it.height>0}
   fun add(quad:WgpuQuad){if(visible(quad.bounds) || quad.rotation!=0f && clips.last().width>0 && clips.last().height>0)output+=quad.copy(clip=clips.last())}
   for(command in commands)when(command){
    is DrawCommand.PushClip->clips+=clips.last().intersect(command.rect)
    DrawCommand.PopClip->{check(clips.size>1){"Unbalanced render clips"};clips.removeAt(clips.lastIndex)}
    is DrawCommand.RoundedRect->add(WgpuQuad(command.bounds,command.color,if(command.stroke>0)WgpuBrush.Stroke else WgpuBrush.Solid,command.radius,command.stroke))
    is DrawCommand.Glass->add(WgpuQuad(command.bounds,command.tint,WgpuBrush.Glass,command.radius))
    is DrawCommand.Line->{val dx=command.x2-command.x1;val dy=command.y2-command.y1;val length=sqrt(dx*dx+dy*dy);if(length>0)add(WgpuQuad(Rect((command.x1+command.x2-length)/2,(command.y1+command.y2-command.width)/2,length,command.width),command.color,radius=command.width/2,rotation=atan2(dy,dx)))}
    is DrawCommand.Pixels->{
     if(!visible(command.bounds))continue
     require(command.width>0 && command.height>0 && command.width.toLong()*command.height<=Int.MAX_VALUE/4 && command.rgba.size.toLong()==command.width.toLong()*command.height*4)
     val previous=images[command.source]
     // A source must describe one immutable image version throughout a submitted frame.
     if(previous?.used==frame)require(previous.serial==command.serial && previous.width==command.width && previous.height==command.height && previous.resource==command.resource){"An image source changed within one frame"}
     val bytes=command.width.toLong()*command.height*4
     if(bytes>imageBytesLimit)throw WgpuResourceLimitException("Image exceeds the image cache budget")
     while(images.values.sumOf{it.width.toLong()*it.height*4}-(previous?.let{it.width.toLong()*it.height*4} ?: 0)+bytes>imageBytesLimit || previous==null && images.size>=imageCacheLimit){
      val old=images.entries.filter{it.value!==previous && it.value.used!=frame}.minByOrNull{it.value.used}
       ?: throw WgpuResourceLimitException("Visible images exceed the image cache budget")
      kernel.removeImage(old.value.id);images.remove(old.key)
     }
     val image=previous ?: Image(id(),Long.MIN_VALUE,0,0,frame).also{images[command.source]=it}
     if(image.serial!=command.serial || image.width!=command.width || image.height!=command.height || image.resource!=command.resource){kernel.upload(image.id,command.width,command.height,command.rgba);image.serial=command.serial;image.width=command.width;image.height=command.height;image.resource=command.resource};image.used=frame
     val region=command.sourceRect;val ratio=command.width.toFloat()/command.height;val box=command.bounds.width/command.bounds.height
     val uv=if(region!=null)Rect(region.x/command.width,region.y/command.height,region.width/command.width,region.height/command.height)else if(ratio>box){val w=box/ratio;Rect((1-w)/2,0f,w,1f)}else{val h=ratio/box;Rect(0f,(1-h)/2,1f,h)}
     add(WgpuQuad(command.bounds,command.tint,WgpuBrush.Image,command.radius,uv=uv,image=image.id))
    }
    is DrawCommand.Text->{
     val value=layout(command.text,command.size,command.emphasized,command.italic,command.monospace)
     if(clips.last().width<=0 || clips.last().height<=0)continue
     for(glyph in value.glyphs){
      val cached=glyphs[glyph.key];val bitmap=if(cached==null)text.glyph(glyph.key)else null
      val left=cached?.left ?: bitmap!!.left;val top=cached?.top ?: bitmap!!.top
      val w=cached?.width ?: bitmap!!.width;val h=cached?.height ?: bitmap!!.height
      val bounds=Rect(command.x+glyph.x+left/scale,command.y+glyph.y-top/scale,w/scale,h/scale)
      if(!visible(bounds))continue
      val s=cached?.also{it.page.used=frame} ?: slot(glyph.key,bitmap!!)
      val tint=if(s.page.format==GlyphFormat.Rgba8)(command.color and 0xff000000.toInt()) or 0x00ffffff else command.color
      add(WgpuQuad(bounds,tint,if(s.page.format==GlyphFormat.Coverage8)WgpuBrush.Glyph else WgpuBrush.Image,uv=Rect(s.x.toFloat()/s.page.edge,s.y.toFloat()/s.page.edge,s.width.toFloat()/s.page.edge,s.height.toFloat()/s.page.edge),image=s.page.id))
     }
    }
   }
   check(clips.size==1){"Unbalanced render clips"}
   pages.filter{it.dirty}.forEach{kernel.upload(it.id,it.edge,it.edge,it.pixels,it.format==GlyphFormat.Coverage8);it.dirty=false}
   lastFrame=kernel.render(clear,output)

  }finally{frameOpen=false;commands.clear()}
 }
 /** Forget account-owned text and pixels between frames without replacing the GPU or font engine. */
 public fun clearContentCaches(){
  alive();check(!frameOpen){"Content caches cannot be cleared while a frame is being recorded"}
  var failure:Throwable?=null
  fun release(block:()->Unit){try{block()}catch(error:Throwable){if(failure==null)failure=error else if(failure!==error)failure!!.addSuppressed(error)}}
  release{clearText()}
  images.values.forEach{image->release{kernel.removeImage(image.id)}}
  pages.forEach{page->release{kernel.removeImage(page.id)}}
  images.clear();pages.clear();glyphs.clear()
  failure?.let{throw it}
 }
 private fun clearText(){var failure:Throwable?=null;layouts.values.forEach{try{it.close()}catch(e:Throwable){if(failure==null)failure=e else failure!!.addSuppressed(e)}};layouts.clear();failure?.let{throw it}}
 override fun close(){if(closed)return;closed=true;frameOpen=false;commands.clear();var failure:Throwable?=null;try{clearText()}catch(e:Throwable){failure=e};images.clear();glyphs.clear();pages.clear();try{kernel.close()}catch(e:Throwable){if(failure==null)failure=e else failure!!.addSuppressed(e)};failure?.let{throw it}}
}
