package com.mcal.imageeditor

import com.mcal.text.TextEngine
import com.mcal.text.TextStyle

/**
 * Creates and closes a text owner for each operation on the calling thread.
 * The application supplies registered fonts and the platform's text-engine factory.
 */
public class TextRasterizer(private val createEngine: () -> TextEngine) {
    public fun rasterize(
        text: String,
        size: Int,
        color: Int,
        font: String = "sans",
        background: Boolean = false,
    ): PixelImage {
        require(text.length in 1..512 && size in 12..256)
        require(text.count { it == '\n' } < 8) { "Text layers support at most eight lines" }
        require(font in setOf("sans", "mono", "serif"))
        val engine = createEngine()
        try {
            // Fit the complete shaped layout; cropping a long label would lose its final letters.
            val initial = TextStyle(size = size.toFloat(), lineHeight = size * 1.35f, family = font)
            val measured = engine.layout(text, initial)
            val fit = try {
                minOf(1f, 2000f / maxOf(1f, measured.metrics.width, measured.metrics.height))
            } finally {
                measured.close()
            }
            val layout = engine.layout(text, initial.copy(size = initial.size * fit, lineHeight = initial.lineHeight * fit))
            val bitmap = try {
                engine.raster(layout, -1, padding = 12)
            } finally {
                layout.close()
            }
            require(bitmap.width in 1..2048 && bitmap.height in 1..2048) { "Text layer exceeds its image bounds" }
            return colorText(PixelImage(bitmap.width, bitmap.height, bitmap.rgba), color, background)
        } finally {
            engine.close()
        }
    }
}
