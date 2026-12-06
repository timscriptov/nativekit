package com.mcal.ui.layout

/** Resolves one pixel transform for rendering, pointer input and platform text editing. */
public object UiViewportScale {
    public fun pixelsPerUnit(
        pixelWidth: Int,
        pixelHeight: Int,
        density: Float,
        userScale: Float = 1f,
        fitSmallDisplay: Boolean = false,
    ): Float {
        require(pixelWidth > 0 && pixelHeight > 0)
        require(density.isFinite() && density > 0f)
        require(userScale.isFinite() && userScale > 0f)
        // Use the stable surface, never the remaining height above an IME. Phone landscape
        // windows need enough layout space for a header, a useful list and its primary action.
        val fitted =
            if (fitSmallDisplay) minOf(density, minOf(pixelWidth, pixelHeight) / 420f) else density
        return fitted * userScale
    }
}
