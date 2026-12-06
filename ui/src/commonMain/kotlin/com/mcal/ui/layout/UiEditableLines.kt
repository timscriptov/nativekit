package com.mcal.ui.layout

import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.theme.UiTextStyle

/** Source ranges preserve whitespace/newlines and never split a UTF-16 pair. */
internal object UiEditableLines {
    data class Line(val start: Int, val end: Int)

    fun wrap(value: String, width: Float, style: UiTextStyle, text: UiTextMeasurer): List<Line> {
        val result = ArrayList<Line>()
        var start = 0
        while (start <= value.length) {
            val newline = value.indexOf('\n', start).let { if (it < 0) value.length else it }
            if (start == newline) result.add(Line(start, start))
            while (start < newline) {
                var end = start
                var space = -1
                while (end < newline) {
                    val next =
                        end +
                            if (
                                value[end].isHighSurrogate() &&
                                    end + 1 < newline &&
                                    value[end + 1].isLowSurrogate()
                            )
                                2
                            else 1
                    if (end > start && text.width(value.substring(start, next), style) > width)
                        break
                    if (value[end].isWhitespace()) space = next
                    end = next
                }
                val split = if (end < newline && space > start) space else end
                result.add(Line(start, split))
                start = split
            }
            if (newline == value.length) break
            start = newline + 1
        }
        return result
    }
}
