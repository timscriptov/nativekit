@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.text
import kotlin.test.*
import kotlinx.cinterop.*
import platform.posix.*
private fun read(path:String):ByteArray {val file=checkNotNull(fopen(path,"rb"));try{check(fseek(file,0,SEEK_END)==0);val size=ftell(file).toInt();rewind(file);return ByteArray(size).also{b->b.usePinned{check(fread(it.addressOf(0),1u,size.toULong(),file)==size.toULong())}}}finally{fclose(file)}}
class NativeTextEngineTest {
 @Test fun shaping_boundaries_carets_and_raster_cross_the_native_library_boundary(){
  val directory=checkNotNull(getenv("NATIVEKIT_FONT_DIRECTORY")).toKString();val library=checkNotNull(getenv("NATIVEKIT_TEXT_LIBRARY")).toKString()
  val engine=NativeTextEngine.open(listOf(read("$directory/Inter.ttf"),read("$directory/NotoSansArabic.ttf")),"ru",library)
  val layout=engine.layout("a😀e\u0301👨‍👩‍👧‍👦b",TextStyle(scale=2f))
  try{
   assertEquals(listOf(0,1,3,5,16,17),layout.graphemeBoundaries)
   assertEquals(1,layout.caret(2,CaretAffinity.Before).offset);assertEquals(3,layout.caret(2,CaretAffinity.After).offset)
   assertTrue(layout.glyphs.isNotEmpty());val glyph=engine.glyph(layout.glyphs.first().key);assertTrue(glyph.pixels.isNotEmpty())
   assertTrue(layout.graphemeBoundaries.contains(layout.hit(25f,10f).offset))
   val raster=engine.raster(layout,0x8064c832.toInt(),4);assertEquals(raster.width*raster.height*4,raster.rgba.size);assertTrue(raster.rgba.indices.filter{it%4==3}.any{raster.rgba[it].toInt()!=0})
  }finally{layout.close()}
  val arabic=engine.layout("لا",TextStyle(family="Noto Sans Arabic"));assertTrue(arabic.caret(0).x>arabic.caret(2).x);arabic.close()
  engine.close();engine.close();layout.close();assertFailsWith<IllegalStateException>{engine.layout("closed")}
 }
}
