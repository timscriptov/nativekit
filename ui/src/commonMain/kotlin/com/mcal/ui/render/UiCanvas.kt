package com.mcal.ui.render

import com.mcal.ui.geometry.UiRect
import com.mcal.ui.theme.UiTextStyle

/** Backend port. pushClip/popClip must be balanced even when nested; coordinates are logical. */
public interface UiCanvas {
    public fun pushClip(rect: UiRect)

    public fun popClip()

    public fun roundRect(rect: UiRect, radius: Float, color: Int)

    public fun strokeRoundRect(rect: UiRect, radius: Float, width: Float, color: Int)

    public fun line(x1: Float, y1: Float, x2: Float, y2: Float, width: Float, color: Int)

    public fun glassRect(rect: UiRect, radius: Float, tint: Int)

    public fun image(image: com.mcal.ui.widget.UiImage, rect: UiRect, tint: Int)

    public fun image(
        image: com.mcal.ui.widget.UiImage,
        rect: UiRect,
        tint: Int,
        source: UiRect,
        cornerRadius: Float,
    )

    /** SDK canvases override this with the exact shaped glyphs; legacy custom canvases may reshape. */
    public fun textLayout(layout: UiTextLayout, x: Float, y: Float, color: Int) {
        val style = layout.style
        text(layout.text, x, y, UiTextStyle(style.size, style.lineHeight, style.weight >= 600,
            fontFamily = style.family, italic = style.italic), color)
    }

    public fun text(text: String, x: Float, y: Float, style: UiTextStyle, color: Int)
}
