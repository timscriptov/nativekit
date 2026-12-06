package com.mcal.ui.theme

public data class UiTheme(
    public val colors: UiColors = UiColors.Dark,
    public val typography: UiTypography = UiTypography(),
    public val shapes: UiShapes = UiShapes(),
    public val motionEnabled: Boolean = true,
    public val springStiffness: Float = 380f,
    public val springDamping: Float = 32f,
    public val liquidGlass: Boolean = false,
    public val locale:String="en",
    public val tabStyle: UiTabStyle = UiTabStyle.Underlined,
) {
    init {
        require(
            springStiffness.isFinite() &&
                springStiffness > 0f &&
                springDamping.isFinite() &&
                springDamping > 0f,
        )
    }
}
