package com.mcal.ui.layout

import com.mcal.ui.unit.Dp

public data class SpacedArrangement(public val spacing: Dp)

public object Arrangement {
    public fun spacedBy(space: Dp): SpacedArrangement = SpacedArrangement(space)

    public val Start: UiHorizontalArrangement = UiHorizontalArrangement.Start
    public val Center: UiHorizontalArrangement = UiHorizontalArrangement.Center
    public val End: UiHorizontalArrangement = UiHorizontalArrangement.End
    public val SpaceBetween: UiHorizontalArrangement = UiHorizontalArrangement.SpaceBetween
    public val SpaceAround: UiHorizontalArrangement = UiHorizontalArrangement.SpaceAround
    public val SpaceEvenly: UiHorizontalArrangement = UiHorizontalArrangement.SpaceEvenly
}

public object Alignment {
    public val TopStart: UiAlignment =
        UiAlignment(UiHorizontalAlignment.Start, UiVerticalAlignment.Top)
    public val TopCenter: UiAlignment =
        UiAlignment(UiHorizontalAlignment.CenterHorizontally, UiVerticalAlignment.Top)
    public val TopEnd: UiAlignment = UiAlignment(UiHorizontalAlignment.End, UiVerticalAlignment.Top)
    public val CenterStart: UiAlignment =
        UiAlignment(UiHorizontalAlignment.Start, UiVerticalAlignment.CenterVertically)
    public val Center: UiAlignment =
        UiAlignment(UiHorizontalAlignment.CenterHorizontally, UiVerticalAlignment.CenterVertically)
    public val CenterEnd: UiAlignment =
        UiAlignment(UiHorizontalAlignment.End, UiVerticalAlignment.CenterVertically)
    public val BottomStart: UiAlignment =
        UiAlignment(UiHorizontalAlignment.Start, UiVerticalAlignment.Bottom)
    public val BottomCenter: UiAlignment =
        UiAlignment(UiHorizontalAlignment.CenterHorizontally, UiVerticalAlignment.Bottom)
    public val BottomEnd: UiAlignment =
        UiAlignment(UiHorizontalAlignment.End, UiVerticalAlignment.Bottom)
    public val Start: UiHorizontalAlignment = UiHorizontalAlignment.Start
    public val CenterHorizontally: UiHorizontalAlignment = UiHorizontalAlignment.CenterHorizontally
    public val End: UiHorizontalAlignment = UiHorizontalAlignment.End
    public val Top: UiVerticalAlignment = UiVerticalAlignment.Top
    public val CenterVertically: UiVerticalAlignment = UiVerticalAlignment.CenterVertically
    public val Bottom: UiVerticalAlignment = UiVerticalAlignment.Bottom
}
