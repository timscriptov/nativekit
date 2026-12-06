package com.mcal.ui.renderer

import com.mcal.rhi.*
import com.mcal.ui.geometry.UiRect
import com.mcal.ui.widget.UiImage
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
}
