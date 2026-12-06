package com.mcal.emoji

/** Original UTF-16 ranges let a renderer keep caret/selection and inline images in agreement. */
public sealed interface EmojiRun {
    public val start: Int
    public val end: Int
    public data class Text(override val start: Int, override val end: Int, public val value: String): EmojiRun
    public data class Glyph(override val start: Int, override val end: Int, public val emoji: Emoji): EmojiRun
}

/** Unknown emoji remain intact text, rather than becoming several unrelated known emoji. */
public fun EmojiCatalog.runs(text: String): List<EmojiRun> {
    val result = ArrayList<EmojiRun>(); var plain = 0
    for (range in EmojiUnicode.ranges(text)) {
        val emoji = find(text.substring(range.start, range.end)) ?: continue
        if (plain < range.start) result.add(EmojiRun.Text(plain, range.start, text.substring(plain, range.start)))
        result.add(EmojiRun.Glyph(range.start, range.end, emoji)); plain = range.end
    }
    if (plain < text.length) result.add(EmojiRun.Text(plain, text.length, text.substring(plain)))
    return result
}
