package com.mcal.ui.layout

import com.mcal.ui.geometry.UiRect
import com.mcal.ui.widget.UiNode

/** A layout snapshot is reused until content, viewport, or scroll changes. */
internal class UiPlacement(
    val node: UiNode,
    val bounds: UiRect,
    val clip: UiRect,
    val lines: List<String>,
    val children: List<UiPlacement>,
    val scrollExtent: Float = 0f,
    val truncated: Boolean = false,
    val richText:UiRichText?=null,
)
