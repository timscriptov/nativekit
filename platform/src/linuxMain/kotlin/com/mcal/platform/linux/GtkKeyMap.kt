package com.mcal.platform.linux

import com.mcal.input.Key
import com.mcal.input.Modifiers

private val letters = listOf(Key.A, Key.B, Key.C, Key.D, Key.E, Key.F, Key.G, Key.H, Key.I, Key.J, Key.K, Key.L, Key.M,
    Key.N, Key.O, Key.P, Key.Q, Key.R, Key.S, Key.T, Key.U, Key.V, Key.W, Key.X, Key.Y, Key.Z)
private val digits = listOf(Key.Digit0, Key.Digit1, Key.Digit2, Key.Digit3, Key.Digit4,
    Key.Digit5, Key.Digit6, Key.Digit7, Key.Digit8, Key.Digit9)
private val functionKeys = listOf(Key.F1, Key.F2, Key.F3, Key.F4, Key.F5, Key.F6,
    Key.F7, Key.F8, Key.F9, Key.F10, Key.F11, Key.F12)

/** GDK key values use XKB keysyms on both X11 and Wayland. */
internal fun gtkKey(keyval: Int): Key {
    val lower = if (keyval in 'A'.code..'Z'.code) keyval + 32 else keyval
    if (lower in 'a'.code..'z'.code) return letters[lower - 'a'.code]
    if (keyval in '0'.code..'9'.code) return digits[keyval - '0'.code]
    if (keyval in 0xffb0..0xffb9) return digits[keyval - 0xffb0]
    return when (keyval) {
        0x20, 0xff80 -> Key.Space
        0xff08 -> Key.Backspace; 0xff09, 0xfe20 -> Key.Tab; 0xff0d, 0xff8d -> Key.Enter
        0xff1b -> Key.Escape; 0xffff, 0xff9f -> Key.Delete; 0xff63, 0xff9e -> Key.Insert
        0xff50, 0xff95 -> Key.Home; 0xff57, 0xff9c -> Key.End
        0xff51, 0xff96 -> Key.Left; 0xff52, 0xff97 -> Key.Up
        0xff53, 0xff98 -> Key.Right; 0xff54, 0xff99 -> Key.Down
        0xff55, 0xff9a -> Key.PageUp; 0xff56, 0xff9b -> Key.PageDown
        0xffe1, 0xffe2 -> Key.Shift; 0xffe3, 0xffe4 -> Key.Control
        0xffe9, 0xffea -> Key.Alt; 0xffe7, 0xffe8, 0xffeb, 0xffec -> Key.Meta
        0xffe5 -> Key.CapsLock; 0xff7f -> Key.NumLock
        in 0xffbe..0xffc9 -> functionKeys[keyval - 0xffbe]
        else -> Key.Unknown
    }
}

internal fun gtkModifiers(state: UInt): Modifiers = Modifiers(
    shift = state and 1u != 0u,
    control = state and 4u != 0u,
    alt = state and 8u != 0u,
    meta = state and ((1u shl 26) or (1u shl 28)) != 0u,
)
