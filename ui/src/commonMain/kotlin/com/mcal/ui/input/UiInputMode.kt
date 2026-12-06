package com.mcal.ui.input

/** Focus ownership is independent from whether a focus ring is currently visible. */
enum class UiInputMode { Touch, Pointer, Keyboard, Gamepad }
data class UiInteractionState(
    val hovered: Boolean = false,
    val focused: Boolean = false,
    val pressed: Boolean = false,
    val selected: Boolean = false,
    val focusVisible: Boolean = false,
)
enum class UiGamepadAction { Up, Down, Left, Right, Confirm, Back, PreviousTab, NextTab, ScrollUp, ScrollDown }
