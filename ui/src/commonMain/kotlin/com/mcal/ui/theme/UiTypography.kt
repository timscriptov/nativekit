package com.mcal.ui.theme

public data class UiTypography(
    public val display: UiTextStyle = UiTextStyle(36f, 44f, true),
    public val headline: UiTextStyle = UiTextStyle(24f, 32f, true),
    public val title: UiTextStyle = UiTextStyle(18f, 26f, true),
    public val body: UiTextStyle = UiTextStyle(14f, 20f),
    public val label: UiTextStyle = UiTextStyle(14f, 20f, true),
    public val caption: UiTextStyle = UiTextStyle(12f, 16f),
)
