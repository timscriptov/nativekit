package com.mcal.ui.text

import com.mcal.ui.text.font.FontStyle

/** Portable styled text; span offsets use the same UTF-16 coordinate space as selection and IME. */
public data class SpanStyle(
    public val color: Int? = null,
    public val fontStyle: FontStyle? = null,
    public val emphasized:Boolean=false,
    public val underline:Boolean=false,
    public val strike:Boolean=false,
    public val monospace:Boolean=false,
    public val background:Int?=null,
    public val tag:String?=null,
    public val hidden:Boolean=false,
)

public class AnnotatedString(
    public val text: String,
    spanStyles: List<Range<SpanStyle>> = emptyList(),
) : CharSequence {
    public data class Range<T>(public val item: T, public val start: Int, public val end: Int) {
        init {
            require(start >= 0 && end >= start)
        }
    }

    public val spanStyles: List<Range<SpanStyle>> = spanStyles.toList()

    init {
        require(this.spanStyles.all { it.end <= text.length })
    }

    override val length: Int
        get() = text.length

    override fun get(index: Int): Char = text[index]

    override fun subSequence(startIndex: Int, endIndex: Int): AnnotatedString =
        AnnotatedString(
            text.substring(startIndex, endIndex),
            spanStyles.mapNotNull { span ->
                val start = maxOf(startIndex, span.start)
                val end = minOf(endIndex, span.end)
                if (end <= start) null else Range(span.item, start - startIndex, end - startIndex)
            },
        )

    override fun equals(other: Any?): Boolean =
        other is AnnotatedString && text == other.text && spanStyles == other.spanStyles

    override fun hashCode(): Int = 31 * text.hashCode() + spanStyles.hashCode()

    override fun toString(): String = text
}
