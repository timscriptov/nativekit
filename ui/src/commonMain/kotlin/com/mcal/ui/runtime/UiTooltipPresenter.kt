package com.mcal.ui.runtime

import com.mcal.ui.geometry.UiRect
import com.mcal.ui.layout.UiTextWrapping
import com.mcal.ui.render.UiCanvas
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.theme.UiTextStyle
import com.mcal.ui.theme.UiTheme
import kotlin.math.floor

/** Overlay layout is cached until its text, available size or typography changes. */
internal class UiTooltipPresenter(private val measurer: UiTextMeasurer) {
    private var lastText: String? = null
    private var lastStyle: UiTextStyle? = null
    private var lastWidth = -1f
    private var lastMaxLines = -1
    private var lines = emptyList<String>()
    private var contentWidth = 0f

    fun clear() {
        lastText = null
    }

    fun draw(
        canvas: UiCanvas,
        theme: UiTheme,
        viewport: UiRect,
        value: String,
        anchorX: Float,
        anchorY: Float,
        rtl: Boolean,
    ): UiRect? {
        if (value.isEmpty() || viewport.width <= 32f || viewport.height <= 32f) return null
        val style = theme.typography.caption
        val margin = 8f
        val padding = 8f
        val maximumWidth = minOf(320f, viewport.width - margin * 2)
        val maximumLines =
            floor((viewport.height - (margin + padding) * 2) / style.lineHeight).toInt()
        if (maximumLines < 1) return null
        val availableText = maximumWidth - padding * 2
        if (
            lastText != value ||
                lastStyle != style ||
                lastWidth != availableText ||
                lastMaxLines != maximumLines
        ) {
            lastText = value
            lastStyle = style
            lastWidth = availableText
            lastMaxLines = maximumLines
            lines = UiTextWrapping.wrap(value, style, availableText, measurer).take(maximumLines)
            contentWidth =
                (lines.maxOfOrNull { measurer.width(it, style) } ?: 0f).coerceAtMost(availableText)
        }
        val width = contentWidth + padding * 2
        val height = lines.size * style.lineHeight + padding * 2
        val x = (anchorX + 12f).coerceIn(viewport.x + margin, viewport.right - width - margin)
        val preferredY =
            if (anchorY + 16f + height + margin <= viewport.bottom) anchorY + 16f
            else anchorY - height - 8f
        val y = preferredY.coerceIn(viewport.y + margin, viewport.bottom - height - margin)
        val bounds = UiRect(x, y, width, height)
        canvas.pushClip(viewport)
        try {
            canvas.roundRect(UiRect(x + 2f, y + 2f, width, height), theme.shapes.small, 0x40000000)
            if (theme.liquidGlass)
                canvas.glassRect(bounds, theme.shapes.small, theme.colors.surfaceContainer)
            else canvas.roundRect(bounds, theme.shapes.small, theme.colors.surfaceContainer)
            canvas.strokeRoundRect(bounds, theme.shapes.small, 1f, theme.colors.outline)
            canvas.pushClip(bounds.inset(padding))
            try {
                lines.forEachIndexed { index, line ->
                    val tx =
                        if (rtl) bounds.right - padding - measurer.width(line, style)
                        else x + padding
                    canvas.text(
                        line,
                        tx,
                        y + padding + index * style.lineHeight,
                        style,
                        theme.colors.onSurface,
                    )
                }
            } finally {
                canvas.popClip()
            }
        } finally {
            canvas.popClip()
        }
        return bounds
    }
}
