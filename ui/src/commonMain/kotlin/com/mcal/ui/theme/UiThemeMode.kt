package com.mcal.ui.theme

public enum class UiThemeMode {
    System,
    Light,
    Dark;

    public fun colors(systemDark: Boolean): UiColors =
        when (this) {
            Light -> UiColors.Light
            Dark -> UiColors.Dark
            System -> if (systemDark) UiColors.Dark else UiColors.Light
        }
}
