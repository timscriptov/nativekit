package com.mcal.ui.text

import com.mcal.ui.input.UiTextEditingState

/** Selection/caret are editor state, independent of the controlled String and recomposition. */
internal class UiTextEditor(initial: String, private val graphemes: (String) -> List<Int>? = { null }) {
    var affinity = com.mcal.text.CaretAffinity.After
    var preferredX: Float? = null
    private var boundaryText: String? = null
    private var boundaryCache: List<Int>? = null
    private fun boundaries(value: String): List<Int>? {
        if (boundaryText != value) { boundaryText = value; boundaryCache = graphemes(value) }
        return boundaryCache
    }
    fun snap(value: String, at: Int, after: Boolean = false): Int {
        val points = boundaries(value) ?: return boundary(value, at)
        val index = at.coerceIn(0, value.length)
        val found = points.binarySearch(index)
        if (found >= 0) return points[found]
        val insertion = -found - 1
        return points[if (after) insertion.coerceAtMost(points.lastIndex) else (insertion - 1).coerceAtLeast(0)]
    }
    fun previous(at: Int): Int {
        val points = boundaries(text) ?: return previous(text, at)
        val index = points.binarySearch(at.coerceIn(0, text.length))
        return points[if (index >= 0) (index - 1).coerceAtLeast(0) else (-index - 2).coerceAtLeast(0)]
    }
    fun next(at: Int): Int {
        val points = boundaries(text) ?: return next(text, at)
        val index = points.binarySearch(at.coerceIn(0, text.length))
        return points[if (index >= 0) (index + 1).coerceAtMost(points.lastIndex) else (-index - 1).coerceAtMost(points.lastIndex)]
    }
    var text = initial
        private set

    var anchor = initial.length
        private set

    var caret = initial.length
        private set

    var composition: TextRange? = null
        private set

    private data class Preedit(val text: String, val selection: TextRange)

    private var preedit: Preedit? = null

    var epoch = 0L
        private set

    private var acknowledged = 0L
    var scrollX = 0f
    var firstLine = 0
    var handlesVisible = false
    val selection
        get() = TextRange(anchor, caret)

    val snapshot
        get() = UiTextEditingState(text, selection, epoch, acknowledged, composition = composition)

    /** Accepted edits acknowledge without moving the selection; external changes remap it. */
    fun reconcile(value: String) {
        if (value == text) return
        var prefix = 0
        while (
            prefix < text.length && prefix < value.length && text[prefix] == value[prefix]
        ) prefix++
        prefix = snap(text, prefix)
        var suffix = 0
        while (
            suffix < text.length - prefix &&
                suffix < value.length - prefix &&
                text[text.lastIndex - suffix] == value[value.lastIndex - suffix]
        ) suffix++
        val oldEnd = text.length - suffix
        val newEnd = value.length - suffix
        fun remap(index: Int): Int =
            when {
                index <= prefix -> index
                index >= oldEnd -> index + value.length - text.length
                else -> prefix + minOf(index - prefix, newEnd - prefix)
            }
        val start = remap(anchor)
        val end = remap(caret)
        text = value
        anchor = snap(value, start)
        caret = snap(value, end)
        localChange()
    }

    fun select(start: Int, end: Int = start) {
        val a = snap(text, start)
        val c = snap(text, end)
        if (anchor == a && caret == c) return
        anchor = a
        caret = c
        localChange()
    }

    fun move(index: Int, extend: Boolean) = select(if (extend) anchor else index, index)

    fun selectWord(at: Int) {
        var start = snap(text, at)
        if (start == text.length && start > 0) start = previous(start)
        var end = next(start)
        if (start < text.length && word(text[start])) {
            while (start > 0 && word(text[previous(start)])) start = previous(start)
            while (end < text.length && word(text[end])) end = next(end)
        }
        select(start, end)
    }

    fun replace(value: String) {
        val range = selection
        text = text.substring(0, range.min) + value + text.substring(range.max)
        caret = snap(text, range.min + value.length)
        anchor = caret
        localChange()
    }

    fun delete(backwards: Boolean, wholeWord: Boolean = false) {
        if(backwards && !wholeWord && anchor==caret && caret>0 && boundaries(text) == null){
            val edit=runCatching{com.mcal.emoji.EmojiUnicode.eraseBefore(text,caret)}.getOrNull()
            if(edit!=null){text=edit.text;caret=edit.cursor;anchor=caret;localChange();return}
        }
        if (anchor == caret) {
            val end =
                if (wholeWord) wordOffset(backwards)
                else if (backwards) previous(caret) else next(caret)
            select(caret, end)
        }
        replace("")
    }

    fun wordOffset(backwards: Boolean): Int {
        var index = caret
        if (backwards) {
            while (index > 0 && text[previous(index)].isWhitespace()) index =
                previous(index)
            while (index > 0 && !text[previous(index)].isWhitespace()) index =
                previous(index)
        } else {
            while (index < text.length && !text[index].isWhitespace()) index = next(index)
            while (index < text.length && text[index].isWhitespace()) index = next(index)
        }
        return index
    }

    fun acceptNative(
        value: String,
        start: Int,
        end: Int,
        expectedEpoch: Long,
        sequence: Long,
        composition: TextRange? = null,
    ): Boolean {
        if (expectedEpoch != epoch || sequence <= acknowledged) return false
        text = value
        anchor = snap(value, start)
        caret = snap(value, end)
        this.composition = normalizeComposition(value, composition)
        preedit = null
        acknowledged = sequence
        return true
    }

    fun setComposition(value: TextRange?) {
        val normalized = normalizeComposition(text, value)
        if (composition == normalized) return
        localChange()
        composition = normalized
    }

    /**
     * SDL preedit is a provisional replacement; its clear event precedes the committed characters.
     */
    fun preedit(value: String?, cursor: Int): Boolean {
        val base = preedit
        if (value.isNullOrEmpty()) {
            if (base == null) return false
            text = base.text
            anchor = base.selection.start
            caret = base.selection.end
            localChange()
            return true
        }
        val original = base ?: Preedit(text, selection)
        val start = original.selection.min
        text =
            original.text.substring(0, start) +
                value +
                original.text.substring(original.selection.max)
        anchor = snap(text, start + cursor.coerceIn(0, value.length))
        caret = anchor
        localChange()
        preedit = original
        composition = normalizeComposition(text, TextRange(start, start + value.length))
        return true
    }

    fun newSession() = localChange()

    private fun localChange() {
        composition = null
        preedit = null
        epoch++
        preferredX = null
        acknowledged = 0L
    }

    private fun normalizeComposition(text: String, range: TextRange?): TextRange? = range?.let {
        val start = snap(text, it.min)
        val end = snap(text, it.max, after = true)
        if (end > start) TextRange(start, end) else null
    }

    companion object {

        private fun word(char: Char) = char.isLetterOrDigit() || char == '_'

        fun boundary(value: String, at: Int): Int {
            val index = at.coerceIn(0, value.length)
            return if (
                index > 0 &&
                    index < value.length &&
                    value[index].isLowSurrogate() &&
                    value[index - 1].isHighSurrogate()
            )
                index - 1
            else index
        }

        fun previous(value: String, at: Int): Int {
            val index = at.coerceIn(0, value.length)
            if (index == 0) return 0
            return boundary(value, index - 1)
        }

        fun next(value: String, at: Int): Int {
            val index = at.coerceIn(0, value.length)
            if (index == value.length) return index
            return index +
                if (
                    value[index].isHighSurrogate() &&
                        index + 1 < value.length &&
                        value[index + 1].isLowSurrogate()
                )
                    2
                else 1
        }
    }
}
