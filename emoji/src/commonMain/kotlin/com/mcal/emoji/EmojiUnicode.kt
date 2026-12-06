package com.mcal.emoji

public data class EmojiEdit(public val text: String, public val cursor: Int)
public data class EmojiRange(public val start: Int, public val end: Int)

/** UTF-16 offsets match our text fields, Android IME, UIKit and browser selection APIs. */
public object EmojiUnicode {
    private fun point(text: String, i: Int): Int {
        val a = text[i].code
        if (a in 0xD800..0xDBFF) {
            require(i + 1 < text.length && text[i + 1].code in 0xDC00..0xDFFF) { "Unpaired high surrogate" }
            return 0x10000 + ((a - 0xD800) shl 10) + text[i + 1].code - 0xDC00
        }
        require(a !in 0xDC00..0xDFFF) { "Unpaired low surrogate" }
        return a
    }
    private fun width(point: Int): Int = if (point > 0xFFFF) 2 else 1
    public fun codepointId(value: String): String {
        require(value.isNotEmpty())
        val result = ArrayList<String>(); var i = 0
        while (i < value.length) { val p = point(value, i); result.add(p.toString(16)); i += width(p) }
        return result.joinToString("-")
    }
    /** Presentation selectors may differ; joiners and skin tones remain significant. */
    public fun lookupKey(value: String): String = value.replace("\uFE0F", "")
    private fun extension(p: Int): Boolean = p in 0xFE00..0xFE0F || p in 0x1F3FB..0x1F3FF || p in 0xE0020..0xE007F || p in 0x300..0x36F || p == 0x20E3
    private fun regional(p: Int): Boolean = p in 0x1F1E6..0x1F1FF

    /** Keep emoji ZWJ sequences, flags, keycaps, modifiers and variation selectors together. */
    public fun ranges(text: String): List<EmojiRange> {
        val result = ArrayList<EmojiRange>(); var i = 0
        while (i < text.length) {
            val start = i; val first = point(text, i); i += width(first)
            if (regional(first) && i < text.length && regional(point(text, i))) i += width(point(text, i))
            while (i < text.length) {
                val p = point(text, i)
                if (extension(p)) { i += width(p); continue }
                if (p == 0x200D && i + 1 < text.length) { i++; i += width(point(text, i)); continue }
                break
            }
            result.add(EmojiRange(start, i))
        }
        return result
    }
    public fun insert(text: String, start: Int, end: Int = start, value: String): EmojiEdit {
        require(start in 0..text.length && end in start..text.length)
        codepointId(value)
        val boundaries = ranges(text)
        val left = boundaries.firstOrNull { start > it.start && start < it.end }?.start ?: start
        val right = boundaries.firstOrNull { end > it.start && end < it.end }?.end ?: end
        return EmojiEdit(text.substring(0, left) + value + text.substring(right), left + value.length)
    }
    public fun eraseBefore(text: String, cursor: Int): EmojiEdit {
        require(cursor in 0..text.length)
        if (cursor == 0) return EmojiEdit(text, 0)
        val range = ranges(text).last { it.start < cursor }
        return EmojiEdit(text.removeRange(range.start, range.end), range.start)
    }
}
