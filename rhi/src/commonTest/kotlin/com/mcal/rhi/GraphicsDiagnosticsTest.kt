package com.mcal.rhi

import com.mcal.text.*
import kotlin.test.*

class GraphicsDiagnosticsTest {
    @Test fun reportsOnlySdkOwnedCacheAndClearsIt() {
        val kernel = object : WgpuKernel {
            override val capabilities = WgpuCapabilities(WgpuBackend.Vulkan, "test", null, 1024)
            override fun resize(width: Int, height: Int, scale: Float) {}
            override fun upload(image: ULong, width: Int, height: Int, pixels: ByteArray, mask: Boolean) {}
            override fun removeImage(image: ULong) {}
            override fun render(clearColor: Int, quads: List<WgpuQuad>) = WgpuFrame.Presented
            override fun close() {}
        }
        val text = object : TextEngine {
            override fun addFont(bytes: ByteArray) = error("unused")
            override fun layout(text: String, style: TextStyle): TextLayout = error("unused")
            override fun glyph(key: GlyphKey): GlyphBitmap = error("unused")
            override fun raster(layout: TextLayout, color: Int, padding: Int): TextBitmap = error("unused")
            override fun close() {}
        }
        val device = WgpuGraphicsDevice(kernel, text)
        try {
            device.resize(10, 10)
            device.beginFrame(0).submit(DrawCommand.Pixels("image", 1, 2, 2, ByteArray(16), Rect(0f, 0f, 2f, 2f)))
            device.present()
            assertEquals(1, device.cacheDiagnostics().cachedImages)
            assertEquals(16L, device.cacheDiagnostics().imageRgbaLogicalBytes)
            assertEquals(0L, device.cacheDiagnostics().glyphAtlasCpuBytes)
            device.clearContentCaches()
            assertEquals(0, device.cacheDiagnostics().cachedImages)
        } finally { device.close() }
    }
}
