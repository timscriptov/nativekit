package com.mcal.ui.input

import com.mcal.ui.runtime.UiScene
import com.mcal.ui.focus.FocusDirection

/** Platform hosts provide semantic buttons/axes. Timing and hysteresis are identical on every OS. */
class UiGamepadNavigator(private val scene: UiScene, private val onBack: () -> Unit) {
    private val navigation=com.mcal.input.GamepadNavigation(
        dispatch={dispatch(UiGamepadAction.entries[it.ordinal])},
        scroll={scene.useInputMode(UiInputMode.Gamepad);scene.scrollFocused(it)},
        release={scene.releaseKey()},
    )
    val active:Boolean get()=navigation.active
    fun button(action:UiGamepadAction,down:Boolean):Boolean=navigation.button(com.mcal.input.NavigationAction.entries[action.ordinal],down)
    fun leftStick(x:Float,y:Float)=navigation.leftStick(x,y)
    fun rightStick(y:Float)=navigation.rightStick(y)
    fun update(seconds:Float):Boolean=navigation.update(seconds)
    fun reset()=navigation.reset()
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
