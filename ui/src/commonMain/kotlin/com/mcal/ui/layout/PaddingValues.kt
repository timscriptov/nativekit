package com.mcal.ui.layout

import com.mcal.ui.geometry.UiInsets
import com.mcal.ui.unit.Dp
import com.mcal.ui.unit.dp

/** Logical start/end padding, resolved by the layout direction of the current scene. */
public data class PaddingValues(
    public val start: Dp = 0.dp,
    public val top: Dp = 0.dp,
    public val end: Dp = 0.dp,
    public val bottom: Dp = 0.dp,
) {
    public constructor(all: Dp) : this(all, all, all, all)

    public constructor(
        horizontal: Dp,
        vertical: Dp,
    ) : this(horizontal, vertical, horizontal, vertical)

    internal fun resolve(rightToLeft: Boolean): UiInsets =
        UiInsets(
            if (rightToLeft) end.value else start.value,
            top.value,
            if (rightToLeft) start.value else end.value,
            bottom.value,
        )
}
