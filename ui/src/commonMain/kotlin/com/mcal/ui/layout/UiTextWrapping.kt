package com.mcal.ui.layout

/** Shared Unicode-safe wrapping for measured text and transient tooltip overlays. */
internal object UiTextWrapping {
    fun wrap(
        value: String,
        style: com.mcal.ui.theme.UiTextStyle,
        width: Float,
        text: com.mcal.ui.render.UiTextMeasurer,
    ): List<String> {
        if (width <= 0f) return emptyList()
        val result = ArrayList<String>()
        for (paragraph in value.split('\n')) {
            if (paragraph.isEmpty()) {
                result.add("")
                continue
            }
            var start = 0
            while (start < paragraph.length) {
                var end = start
                var lastSpace = -1
                while (end < paragraph.length) {
                    val next =
                        end +
                            if (
                                paragraph[end].isHighSurrogate() &&
                                    end + 1 < paragraph.length &&
                                    paragraph[end + 1].isLowSurrogate()
                            )
                                2
                            else 1
                    if (end > start && text.width(paragraph.substring(start, next), style) > width)
                        break
                    if (paragraph[end].isWhitespace()) lastSpace = end
                    end = next
                }
                val split = if (end < paragraph.length && lastSpace > start) lastSpace else end
                result.add(paragraph.substring(start, split))
                start = split
                while (start < paragraph.length && paragraph[start].isWhitespace()) start++
            }
        }
        return result
    }
}
