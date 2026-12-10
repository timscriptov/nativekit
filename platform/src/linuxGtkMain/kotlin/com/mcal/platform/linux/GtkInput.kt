package com.mcal.platform.linux

import com.mcal.input.*
import com.mcal.platform.desktop.utf16Offset

/** Translates only renderer-child events; GTK/WebKit retains its own overlay input. */
internal class GtkInput(
    private val input: InputDispatcher,
    private val text: GtkTextInput,
    private val close: () -> Unit,
    private val changed: () -> Unit,
    private val drop: (String) -> Unit,
) {
    private val keyboard = DeviceId(1)
    private val connected = mutableMapOf<Pair<Long, Int>, DeviceId>()
    private var nextDevice = 1L
    private var windowFocused = false
    private var rendererFocused = false
    private var dispatchedFocus = false
    init { input.dispatch(InputEvent.Connected(InputDevice(keyboard, "Keyboard", DeviceKind.Keyboard))) }
    fun windowFocus(value: Boolean) { windowFocused = value; syncFocus() }
    private fun syncFocus() {
        val next = windowFocused && rendererFocused
        if (next != dispatchedFocus) {
            dispatchedFocus = next; text.focus(next); input.dispatch(InputEvent.Focus(next))
        }
    }
    private fun device(event: GtkEvent): DeviceId {
        return connected.getOrPut(event.device to event.kind) {
            check(connected.size < 256) { "GTK input device limit exceeded" }
            check(nextDevice < Long.MAX_VALUE)
            DeviceId(++nextDevice).also { value -> input.dispatch(InputEvent.Connected(InputDevice(value,
                when (event.kind) { 2 -> "Touch"; 3 -> "Pen"; else -> "Pointer" },
                when (event.kind) { 2 -> DeviceKind.Touch; 3 -> DeviceKind.Pen; else -> DeviceKind.Mouse }))) }
        }
    }
    fun event(event: GtkEvent) {
        when (event.type) {
            1 -> close()
            2, 11 -> changed()
            3 -> windowFocus(event.flags and 16u != 0u)
            14 -> { rendererFocused = event.flags and 16u != 0u; syncFocus() }
            4 -> {
                val action = when (event.action) {
                    1 -> PointerAction.Down; 2 -> PointerAction.Move; 3 -> PointerAction.Up
                    4 -> PointerAction.Cancel; 5 -> PointerAction.Hover; 6 -> PointerAction.Exit; else -> return
                }
                val kind = when (event.kind) { 2 -> PointerKind.Touch; 3 -> PointerKind.Pen; else -> PointerKind.Mouse }
                if (kind != PointerKind.Touch && event.button == 0 && (action == PointerAction.Down || action == PointerAction.Up)) return
                val button = when (event.button) {
                    2 -> PointerButton.Secondary; 3 -> PointerButton.Middle; 4 -> PointerButton.Back
                    5 -> PointerButton.Forward; else -> PointerButton.Primary
                }
                input.dispatch(InputEvent.Pointer(device(event), event.contact, kind, action, event.x, event.y,
                    button, event.pressure.coerceIn(0f, 1f), gtkModifiers(event.modifiers)))
            }
            5 -> input.dispatch(InputEvent.Scroll(device(event), event.x, event.y, event.dx, event.dy,
                ScrollUnit.Line, if (event.flags and 8u != 0u) ScrollPhase.End else ScrollPhase.Update,
                event.flags and 4u != 0u, gtkModifiers(event.modifiers)))
            6 -> {
                val action = when {
                    event.action == 3 -> KeyAction.Up
                    event.action == 1 && event.flags and 1u != 0u -> KeyAction.Repeat
                    event.action == 1 -> KeyAction.Down
                    else -> return
                }
                input.dispatch(InputEvent.Keyboard(keyboard, gtkKey(event.keyval), action, gtkModifiers(event.modifiers),
                    event.hardware, textInputOwnsEditing = event.flags and 2u != 0u))
            }
            7 -> if (event.session == text.imeSession && event.session != 0uL) event.text?.let { input.dispatch(InputEvent.Text(keyboard, it)) }
            8 -> if (event.session == text.imeSession && event.session != 0uL) {
                val value = event.text
                input.dispatch(InputEvent.Preedit(keyboard, value, utf16Offset(value.orEmpty(), event.caret)))
            }
            9 -> text.delete(event)
            10 -> text.clipboard(event)
            12 -> {
                text.reset(); input.dispatch(InputEvent.Focus(false))
                if (dispatchedFocus) input.dispatch(InputEvent.Focus(true))
                check(event.error == 0) { "GTK input queue was reset after error ${event.error}" }
            }
            13 -> error("GTK renderer surface was lost")
            15 -> event.text?.lineSequence()?.map { it.trim() }?.filter { it.isNotEmpty() && !it.startsWith('#') }?.forEach(drop)
        }
        if (event.type in 4..15) changed()
    }
    fun close() { text.focus(false); connected.values.forEach { input.dispatch(InputEvent.Disconnected(it)) }; connected.clear() }
}
