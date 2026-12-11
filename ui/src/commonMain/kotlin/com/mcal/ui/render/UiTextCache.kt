package com.mcal.ui.render

import com.mcal.ui.geometry.UiRect
import com.mcal.ui.theme.UiTextStyle

/** Bounded metrics cache shared by layout and drawing; animated controls don't remeasure labels. */
internal class UiTextCache(private val delegate: UiTextMeasurer) : UiTextMeasurer {
    private data class Key(val text: String, val style: UiTextStyle)

    private val widths = LinkedHashMap<Key, Float>()
    private val ink = LinkedHashMap<Key, UiRect?>()

    override val layoutVersion: Any? get() = delegate.layoutVersion
    override fun editingLayout(text: String, style: UiTextStyle, width: Float?, singleLine: Boolean): UiTextLayout? =
        delegate.editingLayout(text, style, width, singleLine)

    override fun editingLayout(text: String, style: UiTextStyle, width: Float?, singleLine: Boolean, options: com.mcal.text.TextLayoutOptions): UiTextLayout? =
        delegate.editingLayout(text, style, width, singleLine, options)

    override fun inkBounds(text: String, style: UiTextStyle): UiRect? {
        val key = Key(text, style)
        if (ink.containsKey(key)) return ink[key]
        val value = delegate.inkBounds(text, style)
        if (ink.size >= 2048) ink.remove(ink.keys.first())
        ink[key] = value
        return value
    }

    override fun width(text: String, style: UiTextStyle): Float {
        val key = Key(text, style)
        return widths[key]
            ?: delegate.width(text, style).also {
                require(it.isFinite() && it >= 0f) { "Text measurer returned invalid width" }
                if (widths.size >= 2048) widths.remove(widths.keys.first())
                widths[key] = it
            }
    }

    fun clear() {
        widths.clear()
        ink.clear()
    }
}
