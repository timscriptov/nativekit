package com.mcal.ui.widget

/** Immutable vector strokes in a 24-unit viewport, rendered by the host's GPU canvas. */
public class UiIcon(
    public val strokes: List<List<Pair<Float, Float>>>,
    public val glyph: String? = null,
    public val fontFamily: String? = null,
) {
    init {
        require((glyph == null) == (fontFamily == null))
        require(
            strokes.all {
                it.size >= 2 && it.all { p -> p.first.isFinite() && p.second.isFinite() }
            },
        )
    }

    public companion object {
        public fun glyph(fontFamily: String, glyph: String): UiIcon {
            require(fontFamily.isNotBlank() && glyph.isNotEmpty())
            return UiIcon(emptyList(), glyph, fontFamily)
        }
    }
}
