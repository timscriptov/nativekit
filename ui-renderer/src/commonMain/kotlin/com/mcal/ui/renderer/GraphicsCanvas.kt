package com.mcal.ui.renderer

import com.mcal.rhi.*
import com.mcal.ui.geometry.UiRect
import com.mcal.ui.render.UiCanvas
import com.mcal.ui.render.UiTextLayout
import com.mcal.text.TextRect
import com.mcal.ui.theme.UiTextStyle
import com.mcal.ui.widget.UiImage

/** An owned, tightly packed straight-alpha RGBA snapshot. The input buffer is copied once. */
public class UiPixels(
    public val width: Int,
    public val height: Int,
    rgba: ByteArray,
    public val serial: Long,
    public val resource: String? = null,
) {
    init {
        require(width > 0 && height > 0 && width.toLong() * height <= Int.MAX_VALUE / 4)
        require(rgba.size.toLong() == width.toLong() * height * 4)
    }
    internal val bytes: ByteArray = rgba.copyOf()
}

/** Records one frame using the SDK graphics device. A source resolves at most once per frame. */
public class GraphicsCanvas(
    private val commands: CommandBuffer,
    private val images: (String) -> UiPixels? = { null },
    private val placeholder: Int = 0xff17263a.toInt(),
) : UiCanvas {
    private var shapedBytes = 0L
    private val clips = ArrayList<UiRect>()
    private val snapshots = mutableMapOf<String, UiPixels?>()
    private fun UiRect.native() = Rect(x, y, width, height)
    override fun pushClip(rect: UiRect) {
        clips.add(clips.lastOrNull()?.intersect(rect) ?: rect)
        commands.submit(DrawCommand.PushClip(rect.native()))
    }
    override fun popClip() {
        check(clips.isNotEmpty()) { "Unbalanced render clips" }
        clips.removeAt(clips.lastIndex)
        commands.submit(DrawCommand.PopClip)
    }
    override fun textLayout(layout: UiTextLayout, x: Float, y: Float, color: Int) {
        val area = clips.lastOrNull() ?: UiRect(x, y, layout.metrics.width, layout.metrics.height)
        if (area.width <= 0f || area.height <= 0f || layout.text.isEmpty()) return
        val clip = TextRect(area.x - x, area.y - y, area.width, area.height)
        val bitmap = layout.raster(clip, color)
        shapedBytes += bitmap.rgba.size
        require(shapedBytes <= 32L * 1024 * 1024) { "Visible shaped text exceeds the frame memory budget" }
        val scale = layout.style.scale
        val source = "@ui-shaped:${layout.identity}:$color:${clip.x}:${clip.y}:${clip.width}:${clip.height}"
        commands.submit(DrawCommand.Pixels(source, 0, bitmap.width, bitmap.height, bitmap.rgba.copyOf(),
            Rect(x + bitmap.left / scale, y + bitmap.top / scale, bitmap.width / scale, bitmap.height / scale)))
    }
    override fun roundRect(rect: UiRect, radius: Float, color: Int) =
        commands.submit(DrawCommand.RoundedRect(rect.native(), radius, color))
    override fun strokeRoundRect(rect: UiRect, radius: Float, width: Float, color: Int) =
        commands.submit(DrawCommand.RoundedRect(rect.native(), radius, color, width))
    override fun line(x1: Float, y1: Float, x2: Float, y2: Float, width: Float, color: Int) =
        commands.submit(DrawCommand.Line(x1, y1, x2, y2, width, color))
    override fun glassRect(rect: UiRect, radius: Float, tint: Int) =
        commands.submit(DrawCommand.Glass(rect.native(), radius, tint))
    override fun text(text: String, x: Float, y: Float, style: UiTextStyle, color: Int) =
        commands.submit(DrawCommand.Text(text, x, y, style.size, color, style.emphasized, style.italic, style.fontFamily == "mono"))
    override fun image(image: UiImage, rect: UiRect, tint: Int) =
        image(image, rect, tint, UiRect(0f, 0f, image.width.toFloat(), image.height.toFloat()), 0f)
    override fun image(image: UiImage, rect: UiRect, tint: Int, source: UiRect, cornerRadius: Float) {
        val pixels = if (image.source in snapshots) snapshots[image.source]
            else images(image.source).also { snapshots[image.source] = it }
        if (pixels == null) {
            roundRect(rect, cornerRadius, placeholder)
            return
        }
        commands.submit(DrawCommand.Pixels(
            image.source, pixels.serial, pixels.width, pixels.height, pixels.bytes,
            rect.native(), cornerRadius,
            Rect(source.x / image.width * pixels.width, source.y / image.height * pixels.height,
                source.width / image.width * pixels.width, source.height / image.height * pixels.height),
            pixels.resource, tint,
        ))
    }
}
