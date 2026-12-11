package com.mcal.text

import kotlin.test.*

/** These public-API scenarios run unchanged against the native and actual Wasm Rust engines. */
internal class TextRuntimeContract(private val fonts:List<ByteArray>) {
    suspend fun enginesSurviveFactoryCloseAndDisposeTheirLayouts() {
        val runtime=TextRuntime.open()
        val engine=runtime.create(fonts,"ru")
        try {
            runtime.close();runtime.close()
            assertFailsWith<IllegalStateException>{runtime.create(fonts)}
            val layout=engine.layout("after runtime close")
            assertTrue(engine.raster(layout).rgba.isNotEmpty())
            engine.close();engine.close();layout.close()
            assertFailsWith<IllegalStateException>{layout.glyphs}
            assertFailsWith<IllegalStateException>{engine.layout("closed")}
        }finally{engine.close();runtime.close()}
    }
    suspend fun unicodeShapingCaretsRtlAndOwnedPixelsUseOneApi() {
        TextRuntime.open().use { runtime -> runtime.create(fonts,"ru").use { engine ->
            engine.layout("a😀e\u0301👨‍👩‍👧‍👦b",TextStyle(scale=2f)).use { layout ->
                assertEquals(listOf(0,1,3,5,16,17),layout.graphemeBoundaries)
                assertEquals(17,layout.metrics.utf16Length)
                assertEquals(1,layout.caret(2,CaretAffinity.Before).offset)
                assertEquals(3,layout.caret(2,CaretAffinity.After).offset)
                assertTrue(layout.hit(25f,10f).offset in layout.graphemeBoundaries)
                assertTrue(layout.glyphs.isNotEmpty())
                val glyph=engine.glyph(layout.glyphs.first().key)
                assertTrue(glyph.pixels.isNotEmpty())
                val bitmap=engine.raster(layout,0x8064c832.toInt(),4)
                val saved=bitmap.rgba.copyOf()
                assertEquals(bitmap.width*bitmap.height*4,bitmap.rgba.size)
                assertTrue(bitmap.rgba.indices.any{it%4==3 && (bitmap.rgba[it].toInt() and 255) in 1..128})
                engine.raster(layout,0xff00ff00.toInt(),2)
                assertContentEquals(saved,bitmap.rgba)
            }
            engine.layout("لا",TextStyle(family="Noto Sans Arabic")).use { layout ->
                assertTrue(layout.caret(0).x>layout.caret(2).x)
            }
            engine.layout("one two three\nשלום e\u0301",TextStyle(size=18f,lineHeight=24f,width=65f,wrap=TextWrap.WordOrGlyph)).use { layout ->
                assertTrue(layout.metrics.lineCount>1)
                for(offset in 0..layout.metrics.utf16Length){
                    assertTrue(layout.caret(offset,CaretAffinity.Before).offset in layout.graphemeBoundaries)
                    assertTrue(layout.caret(offset,CaretAffinity.After).offset in layout.graphemeBoundaries)
                }
                val selection=layout.selection(0,layout.metrics.utf16Length)
                assertTrue(selection.isNotEmpty())
                assertTrue(selection.all{it.x.isFinite() && it.y.isFinite() && it.width.isFinite() && it.height.isFinite()})
            }
        } }
    }
    suspend fun visualCaretMovementUsesGraphemesAndWrappedBidiGeometry() {
        TextRuntime.open().use { runtime -> runtime.create(fonts).use { engine ->
            engine.layout("a\u0301b\nسلام xyz", TextStyle(width=60f, wrap=TextWrap.WordOrGlyph)).use { layout ->
                val graph = TextCaretGraph(layout)
                val first = layout.caret(0)
                val right = graph.move(first, TextCaretDirection.Right)
                assertEquals(2, right.offset)
                val below = graph.move(first, TextCaretDirection.Down)
                assertTrue(below.y > first.y)
                assertTrue(below.offset in layout.graphemeBoundaries)
                val start = graph.move(below, TextCaretDirection.LineStart)
                val end = graph.move(below, TextCaretDirection.LineEnd)
                assertTrue(start.x <= below.x && below.x <= end.x)
                assertEquals(start.y, end.y)
                for (offset in layout.graphemeBoundaries) for (affinity in CaretAffinity.entries) {
                    val caret = layout.caret(offset, affinity)
                    for (direction in TextCaretDirection.entries) {
                        val next = graph.move(caret, direction)
                        assertTrue(next.offset in layout.graphemeBoundaries)
                        assertTrue(next.x.isFinite() && next.y.isFinite())
                    }
                }
            }
        } }
    }
    suspend fun attributedFontsAndInlineAttachmentsShareNativeAndWasmGeometry() {
        TextRuntime.open().use { runtime -> runtime.create(fonts).use { engine ->
            val source="a👨‍👩‍👧‍👦b"
            val style=TextStyle(width=40f,wrap=TextWrap.WordOrGlyph)
            val options=TextLayoutOptions(fontRuns=listOf(TextFontRun(0,1,italic=true)),
                attachments=listOf(TextInlineAttachment(1,12,34f,27f)))
            engine.layout(source,style,options).use { layout ->
                assertEquals(source,layout.text);assertEquals(listOf(0,1,12,13),layout.graphemeBoundaries)
                val attachment=layout.attachments.single()
                assertEquals(1,attachment.start);assertEquals(12,attachment.end)
                assertEquals(34f,attachment.bounds.width,.01f)
                assertTrue(layout.caret(1).height>=27f)
                assertTrue(layout.metrics.lineCount>1)
                assertTrue(layout.selection(1,12).any { kotlin.math.abs(it.width-34f)<.01f })
                assertTrue(layout.glyphs.none { it.start<12&&it.end>1 })
            }
            assertFailsWith<TextEngineException>{engine.layout("a\u0301",TextStyle(),TextLayoutOptions(fontRuns=listOf(TextFontRun(1,2,italic=true))))}
        } }
    }
    suspend fun failedCreationDoesNotDisposeTheFactoryOrAnotherEngine() {
        TextRuntime.open().use { runtime ->
            assertFailsWith<TextEngineException>{runtime.create(listOf(byteArrayOf(1,2,3)))}
            runtime.create(fonts).use { engine ->
                assertFailsWith<TextEngineException>{engine.layout("invalid",TextStyle(size=Float.NaN))}
                engine.layout("valid").use { layout -> assertTrue(engine.raster(layout).rgba.isNotEmpty()) }
            }
            runtime.create(fonts).use { engine ->
                engine.layout("again").use { assertTrue(it.glyphs.isNotEmpty()) }
            }
        }
    }
    suspend fun convenienceFactoriesAndSiblingEnginesHaveIndependentLifetimes() {
        val first=TextEngine.open(fonts)
        val second=TextEngine.open(fonts)
        try {
            val layout=first.layout("first")
            val key=layout.glyphs.first().key
            assertFailsWith<IllegalArgumentException>{second.glyph(key)}
            first.close();layout.close()
            second.layout("second").use { assertTrue(second.raster(it).rgba.isNotEmpty()) }
        }finally{first.close();second.close()}
    }
}
