package com.mcal.ui.input

import com.mcal.ui.runtime.UiScene
import com.mcal.ui.focus.FocusDirection
import kotlin.math.abs

/** Platform hosts provide semantic buttons/axes. Timing and hysteresis are identical on every OS. */
class UiGamepadNavigator(private val scene: UiScene, private val onBack: () -> Unit) {
    private val pressed = mutableSetOf<UiGamepadAction>()
    private var held: UiGamepadAction? = null
    private var stick: UiGamepadAction? = null
    private var elapsed = 0f
    private var nextRepeat = .36f
    private var scrollAxis = 0f
    val active: Boolean get() = held != null || stick != null || scrollAxis != 0f

    fun button(action: UiGamepadAction, down: Boolean): Boolean {
        if (!down) {
            if (!pressed.remove(action)) return false
            if (held == action) held = null
            scene.releaseKey()
            return true
        }
        if (!pressed.add(action)) return true
        scene.useInputMode(UiInputMode.Gamepad)
        if (action in setOf(UiGamepadAction.Up, UiGamepadAction.Down, UiGamepadAction.Left, UiGamepadAction.Right, UiGamepadAction.ScrollUp, UiGamepadAction.ScrollDown)) held = action
        elapsed = 0f; nextRepeat = .36f
        return dispatch(action)
    }
    fun leftStick(x: Float, y: Float) {
        if (!x.isFinite() || !y.isFinite()) return
        val magnitude = maxOf(abs(x), abs(y))
        val next = if (magnitude < if (stick == null) .56f else .34f) null
            else if (abs(x) > abs(y)) { if (x > 0) UiGamepadAction.Right else UiGamepadAction.Left }
            else if (y > 0) UiGamepadAction.Down else UiGamepadAction.Up
        if (next != stick) { stick = next; elapsed = 0f; nextRepeat = .36f; if (next != null) dispatch(next) }
    }
    fun rightStick(y: Float) { scrollAxis = if (y.isFinite() && abs(y) > .2f) y.coerceIn(-1f, 1f) else 0f }
    fun update(seconds: Float): Boolean {
        if (!seconds.isFinite() || seconds <= 0f) return false
        val dt = seconds.coerceAtMost(.1f)
        var changed = false
        (held ?: stick)?.let { action -> elapsed += dt; if (elapsed >= nextRepeat) { nextRepeat = elapsed + .09f; changed = dispatch(action) } }
        if (scrollAxis != 0f) {
            scene.useInputMode(UiInputMode.Gamepad)
            changed = scene.scrollFocused(scrollAxis * dt * 600f) || changed
        }
        return changed
    }
    fun reset() { pressed.clear(); held = null; stick = null; scrollAxis = 0f; elapsed = 0f; scene.releaseKey() }
    private fun direction(key:UiKey,direction:FocusDirection):Boolean =
        if(scene.textSelection()!=null)scene.moveFocus(direction,UiInputMode.Gamepad)
        else scene.key(key,false,false,UiInputMode.Gamepad)
    private fun dispatch(action: UiGamepadAction): Boolean {
        scene.useInputMode(UiInputMode.Gamepad)
        return when (action) {
            UiGamepadAction.Up -> direction(UiKey.Up,FocusDirection.Up)
            UiGamepadAction.Down -> direction(UiKey.Down,FocusDirection.Down)
            UiGamepadAction.Left -> direction(UiKey.Left,FocusDirection.Left)
            UiGamepadAction.Right -> direction(UiKey.Right,FocusDirection.Right)
            UiGamepadAction.Confirm -> scene.requestKeyboard() || scene.key(UiKey.Enter, false, false, UiInputMode.Gamepad)
            UiGamepadAction.Back -> if (scene.key(UiKey.Escape, false, false, UiInputMode.Gamepad)) true else { onBack(); true }
            UiGamepadAction.PreviousTab -> scene.selectAdjacentTab(false, UiInputMode.Gamepad)
            UiGamepadAction.NextTab -> scene.selectAdjacentTab(true, UiInputMode.Gamepad)
            UiGamepadAction.ScrollUp -> scene.scrollFocused(-180f)
            UiGamepadAction.ScrollDown -> scene.scrollFocused(180f)
        }
    }
}
