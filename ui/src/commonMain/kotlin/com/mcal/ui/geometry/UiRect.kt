package com.mcal.ui.geometry

public data class UiRect(
    public val x: Float,
    public val y: Float,
    public val width: Float,
    public val height: Float,
) {
    public val right: Float
        get() = x + width

    public val bottom: Float
        get() = y + height

    public fun contains(px: Float, py: Float): Boolean =
        px >= x && py >= y && px < right && py < bottom

    public fun intersect(other: UiRect): UiRect {
        val left = maxOf(x, other.x)
        val top = maxOf(y, other.y)
        return UiRect(
            left,
            top,
            (minOf(right, other.right) - left).coerceAtLeast(0f),
            (minOf(bottom, other.bottom) - top).coerceAtLeast(0f),
        )
    }

    public fun inset(value: Float): UiRect =
        UiRect(
            x + value,
            y + value,
            (width - value * 2).coerceAtLeast(0f),
            (height - value * 2).coerceAtLeast(0f),
        )
}
