package com.mcal.text

import kotlin.math.abs

public enum class TextCaretDirection { Left, Right, Up, Down, LineStart, LineEnd }

/** Immutable visual stops from the actual shaped layout. Preserve affinity at BiDi and wrap edges. */
public class TextCaretGraph(layout: TextLayout) {
    private val stops = layout.graphemeBoundaries.flatMap { offset ->
        listOf(layout.caret(offset, CaretAffinity.Before), layout.caret(offset, CaretAffinity.After))
    }.distinctBy { listOf(it.offset, it.x, it.y) }.sortedWith(compareBy<TextCaret> { it.y }.thenBy { it.x }.thenBy { it.offset })

    public fun move(current: TextCaret, direction: TextCaretDirection, preferredX: Float = current.x): TextCaret {
        require(preferredX.isFinite())
        if (stops.isEmpty()) return current
        val row = stops.filter { abs(it.y - current.y) < .01f }
        return when (direction) {
            TextCaretDirection.LineStart -> row.firstOrNull() ?: current
            TextCaretDirection.LineEnd -> row.lastOrNull() ?: current
            TextCaretDirection.Left, TextCaretDirection.Right -> {
                val right = direction == TextCaretDirection.Right
                val target = if (right) row.firstOrNull { it.x > current.x + .01f }
                    else row.lastOrNull { it.x < current.x - .01f }
                target ?: (if (right) stops.firstOrNull { it.y > current.y + .01f }
                    else stops.lastOrNull { it.y < current.y - .01f }) ?: current
            }
            TextCaretDirection.Up, TextCaretDirection.Down -> {
                val down = direction == TextCaretDirection.Down
                val y = if (down) stops.firstOrNull { it.y > current.y + .01f }?.y
                    else stops.lastOrNull { it.y < current.y - .01f }?.y
                stops.filter { y != null && abs(it.y - y) < .01f }.minByOrNull { abs(it.x - preferredX) } ?: current
            }
        }
    }
}

/** For repeated movement retain a [TextCaretGraph] with its layout. */
public fun TextLayout.visualMove(offset: Int, affinity: CaretAffinity, direction: TextCaretDirection, preferredX: Float? = null): TextCaret {
    val current = caret(offset, affinity)
    return TextCaretGraph(this).move(current, direction, preferredX ?: current.x)
}
