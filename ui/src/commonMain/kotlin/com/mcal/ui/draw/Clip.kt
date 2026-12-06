package com.mcal.ui.draw

import com.mcal.ui.Modifier

/** Clip drawing and descendant input to this element's measured bounds. */
public fun Modifier.clipToBounds(): Modifier = copy(clipsToBounds = true)
