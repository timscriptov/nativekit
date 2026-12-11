package com.mcal.ui.renderer

import com.mcal.rhi.*
import com.mcal.ui.geometry.UiRect
import com.mcal.ui.widget.UiImage
import com.mcal.ui.render.UiTextLayout
import com.mcal.text.*
import kotlin.test.*

class GraphicsCanvasTest {
    private val recorded = mutableListOf<DrawCommand>()
    private val commands = object : CommandBuffer {
        override fun beginPass(pass: RenderPass) {}
        override fun endPass() {}
        override fun submit(command: DrawCommand) { recorded += command }
    }
    @Test fun oneFrameFreezesDynamicAndMissingSourcesAndMapsCropAndTint() {
        var calls = 0; var serial = 0L; var missing = true
        val provider: (String) -> UiPixels? = { source -> calls++
            if (source == "missing" && missing) null else UiPixels(4, 4, ByteArray(64), ++serial) }
        val canvas = GraphicsCanvas(commands, provider)
        val image = UiImage("camera", 2, 2)
        val bounds = UiRect(0f, 0f, 20f, 20f)
        canvas.image(image, bounds, 0x80aabbcc.toInt(), UiRect(1f, 0f, 1f, 2f), 5f)
        canvas.image(image, bounds, -1)
        val values = recorded.filterIsInstance<DrawCommand.Pixels>()
        assertEquals(1, calls); assertEquals(values[0].serial, values[1].serial)
        assertSame(values[0].rgba, values[1].rgba)
        assertEquals(Rect(2f, 0f, 2f, 4f), values[0].sourceRect)
        assertEquals(0x80aabbcc.toInt(), values[0].tint); assertEquals(5f, values[0].radius)
        val absent = UiImage("missing", 2, 2)
        canvas.image(absent, bounds, -1); missing = false; canvas.image(absent, bounds, -1)
        assertEquals(2, calls); assertEquals(2, recorded.filterIsInstance<DrawCommand.RoundedRect>().size)
        GraphicsCanvas(commands, provider).image(image, bounds, -1)
        assertEquals(3, calls)
    }
    @Test fun snapshotsOwnTheirInputBuffer() {
        val raw = ByteArray(4) { 40 }
        val pixels = UiPixels(1, 1, raw, 1)
        raw[0] = 90
        GraphicsCanvas(commands, { pixels }).image(UiImage("pixel", 1, 1), UiRect(0f, 0f, 10f, 10f), -1)
        assertEquals(40, recorded.filterIsInstance<DrawCommand.Pixels>().single().rgba[0].toInt())
    }
    @Test fun queuedShapedTextOwnsPixelsAfterTheLayoutCloses() {
        val raw = ByteArray(16) { 90 }
        val layout = object : UiTextLayout {
            override val identity = 42L
            override val text = "A"
            override val style = TextStyle(scale = 2f)
            override val metrics = TextMetrics(10f,20f,1,0,1)
            override val glyphs = emptyList<TextGlyph>()
            override val graphemeBoundaries = listOf(0,1)
            override val caretGraph by lazy { TextCaretGraph(this) }
            override fun caret(offset:Int,affinity:CaretAffinity) = TextCaret(offset,affinity,offset*10f,0f,20f)
            override fun hit(x:Float,y:Float) = caret(if(x<5)0 else 1,CaretAffinity.After)
            override fun selection(start:Int,end:Int) = listOf(TextRect(0f,0f,10f,20f))
            override fun raster(clip:TextRect,color:Int):TextBitmap {
                assertEquals(TextRect(2f,2f,20f,30f),clip)
                return TextBitmap(2,2,4,4,raw)
            }
            override fun close() { raw.fill(0) }
        }
        val canvas=GraphicsCanvas(commands)
        canvas.pushClip(UiRect(10f,20f,20f,30f))
        canvas.textLayout(layout,8f,18f,-1)
        canvas.popClip()
        layout.close()
        val pixels=recorded.filterIsInstance<DrawCommand.Pixels>().single()
        assertEquals(Rect(10f,20f,1f,1f),pixels.bounds)
        assertTrue(pixels.rgba.all { it.toInt()==90 })
        assertTrue(recorded.none { it is DrawCommand.Text })
    }

}
