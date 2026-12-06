package com.mcal.ui.animation

import kotlin.math.abs

/** Bounded fixed-step integration, including resume after a long background pause. */
public class UiSpring(initial: Float = 0f) {
    public var value: Float = initial
        private set

    private var velocity = 0f

    public fun advance(
        target: Float,
        seconds: Float,
        stiffness: Float,
        damping: Float,
        enabled: Boolean,
    ): Float {
        if (!enabled) {
            value = target
            velocity = 0f
            return value
        }
        var remaining = seconds.coerceIn(0f, .1f)
        while (remaining > 0f) {
            val step = minOf(remaining, 1f / 240f)
            velocity += ((target - value) * stiffness - velocity * damping) * step
            value += velocity * step
            remaining -= step
        }
        if (abs(value - target) < .001f && abs(velocity) < .001f) {
            value = target
            velocity = 0f
        }
        return value.coerceIn(0f, 1f)
    }
}
