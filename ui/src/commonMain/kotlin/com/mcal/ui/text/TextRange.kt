package com.mcal.ui.text

/** UTF-16 offsets; reversed ranges retain the moving selection endpoint. */
public data class TextRange(public val start: Int, public val end: Int = start) {
    public companion object {
        public val Zero: TextRange = TextRange(0)
    }

    public fun coerceIn(minimum: Int, maximum: Int): TextRange =
        TextRange(start.coerceIn(minimum, maximum), end.coerceIn(minimum, maximum))

    public val min: Int
        get() = minOf(start, end)

    public val max: Int
        get() = maxOf(start, end)

    public val collapsed: Boolean
        get() = start == end
}
