package com.mcal.ui.render

import com.mcal.ui.geometry.UiRect
import com.mcal.ui.theme.UiColors
import kotlin.math.PI
import kotlin.math.cos

/** Backend-independent wave; the renderer keeps the original rounded shape's antialiasing. */
internal object UiSkeletonPainter {
    fun draw(
        canvas: UiCanvas,
        bounds: UiRect,
        viewport: UiRect,
        radius: Float,
        color: Int,
        highlight: Int,
        elapsed: Float,
        motionEnabled: Boolean,
    ) {
        if (bounds.width <= 0f || bounds.height <= 0f) return
        val r = radius.coerceAtMost(minOf(bounds.width, bounds.height) / 2f)
        canvas.roundRect(bounds, r, color)
        if (!motionEnabled) return

        // A single screen-space wave keeps avatar and text placeholders in sync. No node timers.
        val band = 160f
        val phase = (elapsed % 1.6f) / 1.6f
        val center = viewport.x - band + phase * (viewport.width + band * 2f)
        val left = center - band / 2f
        val step = band / 32f
        val first = maxOf(0, ((bounds.x - left) / step).toInt())
        val end = minOf(32, ((bounds.right - left) / step).toInt() + 1)
        for (i in first until end) {
            val x = maxOf(bounds.x, left + i * step)
            val right = minOf(bounds.right, left + (i + 1) * step)
            if (right <= x) continue
            val strength = ((1f - cos((i + .5f) / 32f * 2f * PI).toFloat()) * .5f)
            // Clip the full SDF shape instead of approximating its curved edge with rectangles.
            canvas.pushClip(UiRect(x, bounds.y, right - x, bounds.height))
            try {canvas.roundRect(bounds, r, UiColors.blend(color, highlight, strength))}
            finally {canvas.popClip()}
        }
    }
}
