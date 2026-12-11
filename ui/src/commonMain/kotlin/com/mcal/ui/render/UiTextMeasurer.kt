package com.mcal.ui.render

import com.mcal.ui.geometry.UiRect
import com.mcal.ui.theme.UiTextStyle

public fun interface UiTextMeasurer {
    public fun width(text: String, style: UiTextStyle): Float

    /** Changes when the host font scale or layout configuration changes. */
    public val layoutVersion: Any? get() = null

    /** Owned shaped editor layout; null preserves compatibility with custom width-only measurers. */
    public fun editingLayout(text: String, style: UiTextStyle, width: Float?, singleLine: Boolean): UiTextLayout? = null

    public fun editingLayout(text: String, style: UiTextStyle, width: Float?, singleLine: Boolean, options: com.mcal.text.TextLayoutOptions): UiTextLayout? =
        editingLayout(text, style, width, singleLine)

    /** Visible ink relative to UiCanvas.text's anchor; null falls back to the line box. */
    public fun inkBounds(text: String, style: UiTextStyle): UiRect? = null
}
