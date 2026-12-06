@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.rhi
import com.mcal.text.*
import kotlinx.cinterop.*
import kotlin.test.*
import platform.posix.*
private fun fontBytes(path:String):ByteArray {val file=checkNotNull(fopen(path,"rb"));try{check(fseek(file,0,SEEK_END)==0);val size=ftell(file).toInt();rewind(file);return ByteArray(size).also{b->b.usePinned{check(fread(it.addressOf(0),1u,size.toULong(),file)==size.toULong())}}}finally{fclose(file)}}
class WgpuFontDrawingTest {
 @Test fun clippedGlyphsNeverAllocateAtlasPagesAndBudgetFailureAllowsANewFrame(){
  val directory=checkNotNull(getenv("NATIVEKIT_FONT_DIRECTORY")).toKString()
  val text=NativeTextEngine.open(listOf(fontBytes("$directory/Inter.ttf")),libraryPath=checkNotNull(getenv("NATIVEKIT_TEXT_LIBRARY")).toKString())
  var uploads=0;var frames=0
  val kernel=object:WgpuKernel {
   override val capabilities=WgpuCapabilities(WgpuBackend.Vulkan,"test",false,1024)
   override fun resize(width:Int,height:Int,scale:Float){}
   override fun upload(image:ULong,width:Int,height:Int,pixels:ByteArray,mask:Boolean){uploads++}
   override fun removeImage(image:ULong){}
   override fun render(clearColor:Int,quads:List<WgpuQuad>):WgpuFrame{frames++;return WgpuFrame.Presented}
   override fun close(){}
  }
  val device=WgpuGraphicsDevice(kernel,text,atlasBytesLimit=1)
  try{
   device.resize(100,100)
   device.beginFrame(0).submit(DrawCommand.Text("offscreen",500f,0f,20f,-1));device.present()
   assertEquals(0,uploads)
   device.beginFrame(0).submit(DrawCommand.Text("visible",0f,0f,20f,-1))
   assertFailsWith<WgpuResourceLimitException>{device.present()}
   assertEquals(0,uploads)
   device.beginFrame(0);device.present();assertEquals(2,frames)
  }finally{device.close();text.close()}
 }
 @Test fun measuring_cpu_raster_and_gpu_glyph_atlas_share_the_same_layout(){
  val directory=checkNotNull(getenv("NATIVEKIT_FONT_DIRECTORY")).toKString()
  val text=NativeTextEngine.open(listOf(fontBytes("$directory/Inter.ttf")),libraryPath=checkNotNull(getenv("NATIVEKIT_TEXT_LIBRARY")).toKString())
  val raw=NativeWgpuContext.open(512,128,scale=2f,software=true,libraryPath=checkNotNull(getenv("NATIVEKIT_WGPU_LIBRARY")).toKString())
  val device=WgpuGraphicsDevice(raw,text)
  val value="AV Привет";val color=0x8064c832.toInt();val layout=text.layout(value,TextStyle(size=20f,scale=2f))
  try {
   device.resize(512,128,2f)
   assertTrue(kotlin.math.abs(device.measureText(value,20f)-layout.metrics.width)<0.001f)
   assertTrue(kotlin.math.abs(layout.caret(layout.metrics.utf16Length).x-layout.metrics.width)<0.001f)
   val frame=device.beginFrame(0);frame.submit(DrawCommand.Text(value,4f,4f,20f,color));device.present()
   val actual=raw.readPixels();val expected=text.raster(layout,color)
   var ink=0
   for(y in 0 until expected.height)for(x in 0 until expected.width){
    val source=(y*expected.width+x)*4;val alpha=expected.rgba[source+3].toInt() and 255;if(alpha>0)ink++
    val xx=8+expected.left+x;val yy=8+expected.top+y;if(xx !in 0 until 512 || yy !in 0 until 128)continue
    val at=(yy*512+xx)*4
    for(c in 0..3){val want=if(c==3)alpha else ((expected.rgba[source+c].toInt() and 255)*alpha+127)/255;val got=actual[at+c].toInt() and 255;assertTrue(kotlin.math.abs(want-got)<=2,"pixel ($xx,$yy,$c): GPU=$got CPU=$want")}
   }
   assertTrue(ink>100)
   device.clearContentCaches()
   val restored=device.beginFrame(0);restored.submit(DrawCommand.Text(value,4f,4f,20f,color));device.present()
   assertContentEquals(actual,raw.readPixels(),"Changing a content owner must rebuild the glyph atlas with the same pixels")
   assertEquals(0,layout.caret(0).offset)
   val stale=frame;device.beginFrame(0);assertFailsWith<IllegalStateException>{stale.submit(DrawCommand.Line(0f,0f,1f,1f,1f,-1))};device.present()
  }finally{layout.close();device.close();text.close()}
 }
}
