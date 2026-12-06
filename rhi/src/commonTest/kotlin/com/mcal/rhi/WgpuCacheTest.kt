package com.mcal.rhi

import com.mcal.text.*
import kotlin.test.*

private object NoText : TextEngine {
    override fun addFont(bytes: ByteArray) = error("Unexpected text operation")
    override fun layout(text: String, style: TextStyle): TextLayout = error("Unexpected text operation")
    override fun glyph(key: GlyphKey): GlyphBitmap = error("Unexpected text operation")
    override fun raster(layout: TextLayout, color: Int, padding: Int): TextBitmap = error("Unexpected text operation")
    override fun close() {}
}

private class RecordingKernel : WgpuKernel {
    override val capabilities = WgpuCapabilities(WgpuBackend.Vulkan, "test", false, 1024)
    val images = mutableMapOf<ULong, Long>()
    var maximumBytes = 0L
    var presented = 0
    override fun resize(width: Int, height: Int, scale: Float) {}
    override fun upload(image: ULong, width: Int, height: Int, pixels: ByteArray, mask: Boolean) {
        images[image] = pixels.size.toLong()
        maximumBytes = maxOf(maximumBytes, images.values.sum())
    }
    override fun removeImage(image: ULong) { images.remove(image) }
    override fun render(clearColor: Int, quads: List<WgpuQuad>): WgpuFrame {
        assertTrue(quads.all { it.image == 0uL || it.image in images })
        presented++
        return WgpuFrame.Presented
    }
    override fun close() { images.clear() }
}

class WgpuCacheTest {
    private fun picture(source: String, serial: Long = 1, edge: Int = 2, x: Float = 0f) =
        DrawCommand.Pixels(source, serial, edge, edge, ByteArray(edge * edge * 4), Rect(x, 0f, 4f, 4f))

    @Test fun previousFramesEvictBeforeUploadAndInvisibleMediaConsumesNoBudget() {
        val kernel = RecordingKernel()
        val device = WgpuGraphicsDevice(kernel, NoText, imageBytesLimit = 16)
        device.resize(20, 20)
        repeat(5) { index ->
            device.beginFrame(0).submit(picture("$index"))
            device.present()
        }
        assertEquals(16L, kernel.maximumBytes)
        val frame = device.beginFrame(0)
        frame.submit(picture("visible"))
        frame.submit(picture("outside", edge = 50, x = 25f))
        device.present()
        assertEquals(1, kernel.images.size)
        assertEquals(16L, kernel.maximumBytes)
        device.close()
    }

    @Test fun aFrameCannotEvictImagesAlreadyReferencedByItsOwnCommands() {
        val kernel = RecordingKernel()
        val device = WgpuGraphicsDevice(kernel, NoText, imageBytesLimit = 16)
        device.resize(20, 20)
        val frame = device.beginFrame(0)
        frame.submit(picture("first"))
        frame.submit(picture("second"))
        assertFailsWith<WgpuResourceLimitException> { device.present() }
        assertEquals(0, kernel.presented)
        assertEquals(16L, kernel.maximumBytes)
        device.beginFrame(0).submit(picture("second"))
        device.present()
        assertEquals(1, kernel.presented)
        device.close()
    }

    @Test fun oneSourceCannotOverwriteAnEarlierQuadInTheSameFrame() {
        val kernel = RecordingKernel()
        val device = WgpuGraphicsDevice(kernel, NoText)
        device.resize(20, 20)
        val frame = device.beginFrame(0)
        frame.submit(picture("camera", 1))
        frame.submit(picture("camera", 2))
        assertFailsWith<IllegalArgumentException> { device.present() }
        device.beginFrame(0).submit(picture("camera", 2))
        device.present()
        assertEquals(1, kernel.presented)
        device.close()
    }
}
