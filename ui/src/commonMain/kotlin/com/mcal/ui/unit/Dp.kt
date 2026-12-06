package com.mcal.ui.unit

public value class Dp(public val value: Float) {
    init {
        require(value.isFinite())
    }
}

public val Int.dp: Dp
    get() = Dp(toFloat())
public val Float.dp: Dp
    get() = Dp(this)
