@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.ui

import com.mcal.text.*
import com.mcal.ui.input.UiKey
import com.mcal.ui.platform.testTag
import com.mcal.ui.render.TextEngineUiTextMeasurer
import com.mcal.ui.render.UiEmojiText
import com.mcal.ui.widget.UiImage
import com.mcal.ui.runtime.*
import com.mcal.ui.theme.UiTextStyle
import kotlinx.cinterop.*
import platform.posix.*
import kotlin.test.*

private fun testFonts(): List<ByteArray> {
    val directory = checkNotNull(getenv("NATIVEKIT_FONT_DIRECTORY")).toKString()
    return listOf("Inter.ttf", "NotoSansArabic.ttf").map { name ->
        val file = checkNotNull(fopen("$directory/$name", "rb"))
        try {
            check(fseek(file,0,SEEK_END)==0); val size=ftell(file).toInt(); rewind(file)
            ByteArray(size).also { bytes -> bytes.usePinned { check(fread(it.addressOf(0),1u,size.toULong(),file)==size.toULong()) } }
        } finally { fclose(file) }
    }
}
class ShapedEditorRuntimeTest {
    @Test fun editorDeletionUsesRealEngineExtendedGraphemeBoundaries() {
        NativeTextEngine.open(testFonts()).use { engine ->
            val text=mutableStateOf("a\u0301🇺🇸b")
            val scene=UiScene(TextEngineUiTextMeasurer(engine))
            scene.setContent { TextField(text.value,{text.value=it},Modifier.width(250f).height(48f).testTag("editor")) }
            scene.prepare(300f,100f);scene.focus("editor")
            scene.selectText(6);scene.key(UiKey.Backspace)
            assertEquals("a\u0301b",text.value)
            scene.key(UiKey.Backspace)
            assertEquals("b",text.value)
            scene.close()
            engine.layout("engine stays borrowed").use { assertTrue(it.glyphs.isNotEmpty()) }
        }
    }
    @Test fun croppedUiPixelsEqualTheSameNativeShapedGlyphRaster() {
        NativeTextEngine.open(testFonts()).use { engine ->
            val adapter=TextEngineUiTextMeasurer(engine) { 2f }
            val text="AV سلام e\u0301"
            val style=UiTextStyle(18f,24f)
            val color=0x8064c832.toInt()
            val clip=TextRect(4f,0f,50f,24f)
            val ui=adapter.editingLayout(text,style,null,true)
            try {
                val actual=ui.raster(clip,color)
                engine.layout(text,TextStyle(size=18f,lineHeight=24f,scale=2f)).use { reference ->
                    val expected=engine.raster(reference,color)
                    val cropped=ByteArray(actual.rgba.size)
                    for(y in 0 until actual.height)for(x in 0 until actual.width){
                        val sx=actual.left+x-expected.left;val sy=actual.top+y-expected.top
                        if(sx in 0 until expected.width && sy in 0 until expected.height)
                            expected.rgba.copyInto(cropped,(y*actual.width+x)*4,(sy*expected.width+sx)*4,(sy*expected.width+sx)*4+4)
                    }
                    assertContentEquals(cropped,actual.rgba)
                }
            } finally { ui.close() }
        }
    }
    @Test fun sdkEmojiImagesUseTheEngineAttachmentAdvanceAndOriginalSourceOffsets() {
        NativeTextEngine.open(testFonts()).use { engine ->
            val emoji=UiEmojiText(TextEngineUiTextMeasurer(engine))
            emoji.images={UiImage("emoji/${it.id}",it.asset.width,it.asset.height)}
            val style=UiTextStyle(20f,28f)
            val source="a👨‍👩‍👧‍👦b"
            val layout=assertNotNull(emoji.editingLayout(source,style,50f,false,TextLayoutOptions(fontRuns=listOf(TextFontRun(0,1,italic=true)))))
            try {
                assertEquals(source,layout.text)
                assertEquals(listOf(0,1,12,13),layout.graphemeBoundaries)
                val image=layout.inlineImages.single()
                assertEquals(22.4f,image.placement.bounds.width,.01f)
                assertEquals(1,image.placement.start);assertEquals(12,image.placement.end)
                assertTrue(layout.glyphs.none{it.start<12&&it.end>1})
            } finally {layout.close()}
        }
    }

    @Test fun accessibilityRectanglesMatchTheRealBidiLayoutAfterFieldClippingAndScrolling() {
        NativeTextEngine.open(testFonts()).use { engine ->
            val source="abc سلام xyz"
            val scene=UiScene(TextEngineUiTextMeasurer(engine))
            scene.setContent { TextField(source,{},Modifier.width(90f).height(48f).testTag("editor")) }
            scene.prepare(300f,100f);scene.focus("editor");scene.selectText(0)
            val node=scene.semantics().single{it.key=="editor"}
            val geometry=assertNotNull(node.textGeometry)
            assertTrue(geometry.available);assertTrue(geometry.graphemes.isNotEmpty())
            val style=scene.theme.typography.body
            engine.layout(source,TextStyle(size=style.size,lineHeight=style.lineHeight)).use { layout ->
                val originX=12f
                val originY=(48f-layout.metrics.height)/2f
                val clip=com.mcal.ui.geometry.UiRect(12f,originY,66f,layout.metrics.height)
                val expected=layout.graphemeBoundaries.zipWithNext().flatMap { (start,end) ->
                    layout.selection(start,end).mapNotNull { rect ->
                        val window=com.mcal.ui.geometry.UiRect(originX+rect.x,originY+rect.y,rect.width,rect.height)
                        val clipped=window.intersect(clip)
                        if(clipped.width<=0f||clipped.height<=0f)null else Triple(start,end,clipped)
                    }
                }
                assertEquals(expected.map{it.first to it.second},geometry.graphemes.map{it.start to it.end})
                for((actual,reference)in geometry.graphemes.zip(expected))assertEquals(reference.third,actual.bounds)
            }
            scene.selectText(source.length)
            val shifted=assertNotNull(scene.semantics().single{it.key=="editor"}.textGeometry)
            assertNotEquals(geometry.graphemes.first().start,shifted.graphemes.first().start)
            assertTrue(shifted.graphemes.all{it.bounds.x>=12f&&it.bounds.right<=78.001f})
            assertTrue(shifted.graphemes.any{it.rightToLeft})
            scene.close()
        }
    }

}
