package com.mcal.ui.render

import com.mcal.text.*
import com.mcal.ui.theme.UiTextStyle
import kotlin.math.*

/** Owned geometry with bounded, immutable cropped raster snapshots. The engine is borrowed. */
public interface UiTextLayout : TextLayout {
    public val identity: Long
    public val caretGraph: TextCaretGraph
    public val inlineImages: List<UiInlineImage> get() = emptyList()
    public fun raster(clip: TextRect, color: Int): TextBitmap
}

public data class UiInlineImage(public val placement: TextPlacedAttachment, public val image: com.mcal.ui.widget.UiImage)
private object LayoutIdentities { val next = kotlinx.atomicfu.atomic(1L) }

/** One adapter per host UI owner. Closing layouts releases their cached pixels; fonts stay borrowed. */
public class TextEngineUiTextMeasurer(
    private val engine: TextEngine,
    private val scale: () -> Float = { 1f },
) : UiTextMeasurer {
    private val rasterBytesLimit: Int = 8 * 1024 * 1024
    private data class RasterKey(val identity: Long, val clip: TextRect, val color: Int)
    private val rasters = LinkedHashMap<RasterKey, TextBitmap>()
    private var rasterBytes = 0
    private fun engineStyle(value: UiTextStyle, width: Float? = null, singleLine: Boolean = true): TextStyle =
        TextStyle(value.size, value.lineHeight, scale(), value.fontFamily ?: "sans",
            if (value.emphasized) 700 else 400, value.italic, width, if (singleLine) TextWrap.None else TextWrap.WordOrGlyph)

    override val layoutVersion: Any get() = scale()
    override fun width(text: String, style: UiTextStyle): Float = engine.layout(text, engineStyle(style)).use { it.metrics.width }
    override fun editingLayout(text: String, style: UiTextStyle, width: Float?, singleLine: Boolean): UiTextLayout =
        editingLayout(text, style, width, singleLine, TextLayoutOptions())
    override fun editingLayout(text: String, style: UiTextStyle, width: Float?, singleLine: Boolean, options: TextLayoutOptions): UiTextLayout =
        OwnedLayout(engine.layout(text, engineStyle(style, if (singleLine) null else width, singleLine), options))

    private inner class OwnedLayout(private val delegate: TextLayout) : UiTextLayout, TextLayout by delegate {
        override val identity: Long = LayoutIdentities.next.getAndIncrement()
        override val caretGraph: TextCaretGraph by lazy { TextCaretGraph(delegate) }
        private var closed = false
        override fun raster(clip: TextRect, color: Int): TextBitmap {
            check(!closed) { "Text layout is closed" }
            require(listOf(clip.x, clip.y, clip.width, clip.height).all { it.isFinite() } && clip.width > 0 && clip.height > 0)
            val key = RasterKey(identity, clip, color)
            rasters.remove(key)?.let { rasters[key] = it; return it }
            val bitmap = rasterGlyphs(delegate, clip, color)
            if (bitmap.rgba.size <= rasterBytesLimit) {
                while (rasterBytes + bitmap.rgba.size > rasterBytesLimit && rasters.isNotEmpty()) {
                    rasterBytes -= rasters.remove(rasters.keys.first())!!.rgba.size
                }
                rasters[key] = bitmap
                rasterBytes += bitmap.rgba.size
            }
            return bitmap
        }
        override fun close() {
            if (closed) return
            closed = true
            rasters.keys.filter { it.identity == identity }.forEach { rasterBytes -= rasters.remove(it)!!.rgba.size }
            delegate.close()
        }
    }

    private fun rasterGlyphs(layout: TextLayout, clip: TextRect, color: Int): TextBitmap {
        val factor = layout.style.scale
        require(clip.width * factor <= 8192f && clip.height * factor <= 8192f && abs(clip.x * factor) < 1e8f && abs(clip.y * factor) < 1e8f) { "Invalid visible editor raster" }
        val left = floor(clip.x * factor).toInt()
        val top = floor(clip.y * factor).toInt()
        val width = (ceil((clip.x + clip.width) * factor).toInt() - left).coerceAtLeast(1)
        val height = (ceil((clip.y + clip.height) * factor).toInt() - top).coerceAtLeast(1)
        require(width.toLong() * height * 4 <= rasterBytesLimit) { "Visible editor raster exceeds its memory budget" }
        val pixels = ByteArray(width * height * 4)
        val alpha = color ushr 24
        for (glyph in layout.glyphs) {
            if (glyph.y + layout.style.lineHeight < clip.y || glyph.y - layout.style.lineHeight > clip.y + clip.height) continue
            val bitmap = engine.glyph(glyph.key)
            val x = (glyph.x * factor).roundToInt() + bitmap.left - left
            val y = (glyph.y * factor).roundToInt() - bitmap.top - top
            for (row in maxOf(0, -y) until minOf(bitmap.height, height - y)) {
                for (column in maxOf(0, -x) until minOf(bitmap.width, width - x)) {
                    val source = row * bitmap.width + column
                    val at = ((y + row) * width + x + column) * 4
                    val rgba = bitmap.format == GlyphFormat.Rgba8
                    val coverage = (bitmap.pixels[if (rgba) source * 4 + 3 else source].toInt() and 255)
                    val sa = (coverage * alpha + 127) / 255
                    if (sa == 0) continue
                    val da = pixels[at + 3].toInt() and 255
                    val combined = sa * 255 + da * (255 - sa)
                    for (channel in 0..2) {
                        val component = if (rgba) bitmap.pixels[source * 4 + channel].toInt() and 255
                            else (color ushr (16 - channel * 8)) and 255
                        pixels[at + channel] = ((component * sa * 255 + (pixels[at + channel].toInt() and 255) * da * (255 - sa) + combined / 2) / combined).toByte()
                    }
                    pixels[at + 3] = ((combined + 127) / 255).toByte()
                }
            }
        }
        return TextBitmap(width, height, left, top, pixels)
    }
}
