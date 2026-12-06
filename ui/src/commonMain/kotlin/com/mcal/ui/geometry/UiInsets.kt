package com.mcal.ui.geometry

public data class UiInsets(
    public val left: Float = 0f,
    public val top: Float = 0f,
    public val right: Float = 0f,
    public val bottom: Float = 0f,
) {
    init {
        require(listOf(left, top, right, bottom).all { it.isFinite() && it >= 0f })
    }
}
