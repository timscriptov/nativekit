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
    var uploads = 0
    var closed = false
    var quads = emptyList<WgpuQuad>()
    override fun resize(width: Int, height: Int, scale: Float) {}
    override fun upload(image: ULong, width: Int, height: Int, pixels: ByteArray, mask: Boolean) {
        uploads++
        images[image] = pixels.size.toLong()
        maximumBytes = maxOf(maximumBytes, images.values.sum())
    }
    override fun removeImage(image: ULong) { images.remove(image) }
    override fun render(clearColor: Int, quads: List<WgpuQuad>): WgpuFrame {
        this.quads = quads
        assertTrue(quads.all { it.image == 0uL || it.image in images })
        presented++
        return WgpuFrame.Presented
    }
    override fun close() { closed = true; images.clear() }
}

class WgpuCacheTest {
    @Test fun graphicsCapabilitiesPreserveWebGlAndUnknownAcceleration() {
        val kernel = object : WgpuKernel by RecordingKernel() {
            override val capabilities = WgpuCapabilities(WgpuBackend.WebGL2, "private browser adapter", null, 1024)
        }
        WgpuGraphicsDevice(kernel, NoText).use { device ->
            assertEquals(Backend.WEBGL2, device.capabilities.backend)
            assertNull(device.capabilities.hardwareAccelerated)
        }
    }

    @Test fun differentlyTintedInstancesShareOneTextureWithoutLosingTheirColors() {
        val kernel = RecordingKernel()
        val device = WgpuGraphicsDevice(kernel, NoText)
        device.resize(20, 20)
        val frame = device.beginFrame(0)
        frame.submit(picture("same").copy(tint = 0x80aabbcc.toInt()))
        frame.submit(picture("same").copy(tint = 0xff112233.toInt()))
        device.present()
        assertEquals(1, kernel.uploads)
        assertEquals(listOf(0x80aabbcc.toInt(), 0xff112233.toInt()), kernel.quads.map { it.color })
        assertEquals(kernel.quads[0].image, kernel.quads[1].image)
        device.close()
    }
    private fun picture(source: String, serial: Long = 1, edge: Int = 2, x: Float = 0f) =
        DrawCommand.Pixels(source, serial, edge, edge, ByteArray(edge * edge * 4), Rect(x, 0f, 4f, 4f))

    @Test fun resourceChangesAndOwnerChangesCannotReuseAnotherFilesPixels() {
        val kernel = RecordingKernel()
        val device = WgpuGraphicsDevice(kernel, NoText)
        device.resize(20, 20)
        device.beginFrame(0).submit(picture("preview").copy(resource = "first-file"))
        device.present()
        device.beginFrame(0).submit(picture("preview").copy(resource = "second-file"))
        device.present()
        assertEquals(2, kernel.uploads)
        device.clearContentCaches()
        assertTrue(kernel.images.isEmpty())
        assertFalse(kernel.closed)
        val frame = device.beginFrame(0)
        assertFailsWith<IllegalStateException> { device.clearContentCaches() }
        frame.submit(picture("preview").copy(resource = "second-file"))
        device.present()
        assertEquals(3, kernel.uploads)
        assertEquals(1, kernel.images.size)
        device.close()
    }

    @Test fun changingContentOwnersReleasesTextWithoutClosingTheBorrowedFontEngine() {
        var created = 0
        var released = 0
        var fontsClosed = false
        val text = object : TextEngine by NoText {
            override fun layout(text: String, style: TextStyle): TextLayout {
                created++
                val content = text
                val typography = style
                return object : TextLayout {
                    override val text = content
                    override val style = typography
                    override val metrics = TextMetrics(50f, 20f, 1, 0, text.length)
                    override val glyphs = emptyList<TextGlyph>()
                    override val graphemeBoundaries = emptyList<Int>()
                    override fun caret(offset: Int, affinity: CaretAffinity): TextCaret = error("Unused")
                    override fun hit(x: Float, y: Float): TextCaret = error("Unused")
                    override fun selection(start: Int, end: Int): List<TextRect> = error("Unused")
                    override fun close() { released++ }
                }
            }
            override fun close() { fontsClosed = true }
        }
        val kernel = RecordingKernel()
        val device = WgpuGraphicsDevice(kernel, text)
        repeat(2) { device.measureText("account one", 20f) }
        assertEquals(1, created)
        device.clearContentCaches()
        assertEquals(1, released)
        assertFalse(fontsClosed)
        assertFalse(kernel.closed)
        device.measureText("account one", 20f)
        assertEquals(2, created)
        device.close()
        assertEquals(2, released)
        assertFalse(fontsClosed)
        assertTrue(kernel.closed)
        text.close()
        assertTrue(fontsClosed)
    }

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
