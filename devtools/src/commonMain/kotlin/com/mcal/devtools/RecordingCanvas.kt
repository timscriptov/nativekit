package com.mcal.devtools

import com.mcal.ui.geometry.UiRect
import com.mcal.ui.render.UiCanvas
import com.mcal.ui.theme.UiTextStyle
import com.mcal.ui.widget.UiImage

public sealed interface PreviewCommand {
    public data class PushClip(public val bounds: UiRect) : PreviewCommand
    public data object PopClip : PreviewCommand
    public data class Rect(public val bounds: UiRect, public val radius: Float, public val color: Int, public val stroke: Float = 0f) : PreviewCommand
    public data class Line(public val x1: Float, public val y1: Float, public val x2: Float, public val y2: Float, public val width: Float, public val color: Int) : PreviewCommand
    public data class Glass(public val bounds: UiRect, public val radius: Float, public val tint: Int) : PreviewCommand
    public data class Image(public val image: UiImage, public val bounds: UiRect, public val tint: Int, public val source: UiRect?, public val radius: Float) : PreviewCommand
    public data class Text(public val text: String, public val x: Float, public val y: Float, public val style: UiTextStyle, public val color: Int) : PreviewCommand
}
/** A bounded command preview, not a pixel screenshot or a substitute for shaped glyph rendering. */
public class RecordingCanvas(private val maximumCommands: Int = 8192, private val maximumText: Int = 1024) : UiCanvas {
    init { require(maximumCommands in 1..65536 && maximumText in 0..65536) }
    private val commands = ArrayList<PreviewCommand>()
    private var recordedText = 0
    public var truncated: Boolean = false; private set
    public fun snapshot(): List<PreviewCommand> = commands.toList()
    public fun clear() { commands.clear(); recordedText = 0; truncated = false }
    private fun add(value: PreviewCommand) { if (commands.size < maximumCommands) commands.add(value) else truncated = true }
    override fun pushClip(rect: UiRect) = add(PreviewCommand.PushClip(rect))
    override fun popClip() = add(PreviewCommand.PopClip)
    override fun roundRect(rect: UiRect, radius: Float, color: Int) = add(PreviewCommand.Rect(rect, radius, color))
    override fun strokeRoundRect(rect: UiRect, radius: Float, width: Float, color: Int) = add(PreviewCommand.Rect(rect, radius, color, width))
    override fun line(x1: Float, y1: Float, x2: Float, y2: Float, width: Float, color: Int) = add(PreviewCommand.Line(x1, y1, x2, y2, width, color))
    override fun glassRect(rect: UiRect, radius: Float, tint: Int) = add(PreviewCommand.Glass(rect, radius, tint))
    private fun boundedImage(image: UiImage): UiImage {
        if (image.source.length <= 1024) return image
        truncated = true
        return image.copy(source = image.source.take(1023) + "…")
    }
    override fun image(image: UiImage, rect: UiRect, tint: Int) = add(PreviewCommand.Image(boundedImage(image), rect, tint, null, 0f))
    override fun image(image: UiImage, rect: UiRect, tint: Int, source: UiRect, cornerRadius: Float) = add(PreviewCommand.Image(boundedImage(image), rect, tint, source, cornerRadius))
    override fun text(text: String, x: Float, y: Float, style: UiTextStyle, color: Int) {
        if (commands.size >= maximumCommands) { truncated = true; return }
        val count = minOf(text.length, maximumText, 262144 - recordedText)
        if (count < text.length) truncated = true
        recordedText += count
        add(PreviewCommand.Text(text.take(count), x, y, style, color))
    }
}
