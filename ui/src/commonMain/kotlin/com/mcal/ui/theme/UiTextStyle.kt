package com.mcal.ui.theme

public data class UiTextStyle(
    public val size: Float,
    public val lineHeight: Float,
    public val emphasized: Boolean = false,
    public val dropShadow: Boolean = false,
    public val fontFamily: String? = null,
    public val italic: Boolean = false,
) {
    init {
        require(size.isFinite() && size > 0f && lineHeight.isFinite() && lineHeight >= size)
    }
}
