package com.mcal.ui.render

import com.mcal.ui.geometry.UiRect
import com.mcal.ui.theme.UiTextStyle

public fun interface UiTextMeasurer {
    public fun width(text: String, style: UiTextStyle): Float

    /** Visible ink relative to UiCanvas.text's anchor; null falls back to the line box. */
    public fun inkBounds(text: String, style: UiTextStyle): UiRect? = null
}
