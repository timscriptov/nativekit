package com.mcal.ui.input

import com.mcal.ui.Modifier

public data class KeyEvent(
    public val key: UiKey,
    public val isShiftPressed: Boolean,
    public val isCtrlPressed: Boolean,
)

public object Key {
    public val DirectionLeft: UiKey = UiKey.Left
    public val DirectionRight: UiKey = UiKey.Right
}

public fun Modifier.onKeyEvent(onKeyEvent: (KeyEvent) -> Boolean): Modifier =
    copy(onKeyEvent = onKeyEvent)
