package com.mcal.ui.widget

/** Host-resolved image resource. Decoding and GPU ownership belong to the canvas implementation. */
public data class UiImage(
    public val source: String,
    public val width: Int,
    public val height: Int,
) {
    init {
        require(source.isNotBlank() && width > 0 && height > 0)
    }
}
