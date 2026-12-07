package com.mcal.platform

import com.mcal.input.*

internal data class AndroidPointer(val id: Long, val x: Float, val y: Float, val pressure: Float, val tool: Int)
internal data class AndroidMotion(
    val device: Int, val source: Int, val action: Int, val buttons: Int, val meta: Int,
    val pointers: List<AndroidPointer>, val axes: Map<Int, Float> = emptyMap(),
)

/** NDK values are translated here; no Android types escape the SDK's input boundary. */
internal class AndroidInputTranslator(private val input: InputDispatcher) {
    private val devices = mutableSetOf<DeviceId>()
    private val mouseButtons = mutableMapOf<DeviceId, Int>()
    private val contacts = mutableMapOf<Pair<DeviceId, Long>, InputEvent.Pointer>()
    var scale: Float = 1f
        set(value) { require(value.isFinite() && value > 0f); field = value }

    private fun device(native: Int, kind: DeviceKind): DeviceId = DeviceId(native.toLong()).also {
        if (devices.add(it)) input.dispatch(InputEvent.Connected(InputDevice(it, "Android input $native", kind)))
    }
    fun focus(focused: Boolean) {
        if (!focused) { mouseButtons.clear(); contacts.clear() }
        input.dispatch(InputEvent.Focus(focused))
    }
    fun disconnect(native: Int) {
        val id = DeviceId(native.toLong())
        mouseButtons.remove(id); contacts.keys.removeAll { it.first == id }
        if (devices.remove(id)) input.dispatch(InputEvent.Disconnected(id))
    }
    fun key(native: Int, source: Int, code: Int, action: Int, meta: Int, scanCode: Int, repeat: Int,
        textInputOwnsEditing: Boolean = false): Boolean {
        if (action !in 0..1) return false
        val gamepad = source and 0x401 == 0x401 || source and 0x201 == 0x201
        val id = device(native, if (gamepad) DeviceKind.Gamepad else DeviceKind.Keyboard)
        if (gamepad) {
            val button = when (code) {
                96 -> GamepadButton.A; 97 -> GamepadButton.B; 99 -> GamepadButton.X; 100 -> GamepadButton.Y
                102 -> GamepadButton.LeftShoulder; 103 -> GamepadButton.RightShoulder
                106 -> GamepadButton.LeftStick; 107 -> GamepadButton.RightStick
                108 -> GamepadButton.Start; 109 -> GamepadButton.Back; 110 -> GamepadButton.Guide
                19 -> GamepadButton.DpadUp; 20 -> GamepadButton.DpadDown
                21 -> GamepadButton.DpadLeft; 22 -> GamepadButton.DpadRight
                else -> null
            }
            if (button != null) return input.dispatch(InputEvent.Button(id, button, action == 0))
            if (code == 104 || code == 105) return input.dispatch(InputEvent.Axis(id,
                if (code == 104) GamepadAxis.LeftTrigger else GamepadAxis.RightTrigger, if (action == 0) 1f else 0f))
            if (code in 188..203) return input.dispatch(InputEvent.JoystickButton(id, code - 188, action == 0))
        }
        val key = KeyMaps.androidKeyCode(code)
        if (key == Key.Unknown) return false
        return input.dispatch(InputEvent.Keyboard(id, key,
            if (action == 1) KeyAction.Up else if (repeat > 0) KeyAction.Repeat else KeyAction.Down,
            KeyMaps.androidModifiers(meta), scanCode, textInputOwnsEditing = textInputOwnsEditing))
    }
    fun motion(value: AndroidMotion): Boolean {
        var handled = false
        fun emit(event: InputEvent) { handled = input.dispatch(event) || handled }
        if (value.source and 0x1000010 == 0x1000010) {
            val id = device(value.device, DeviceKind.Gamepad)
            fun axis(index: Int) = value.axes[index] ?: 0f
            for ((native, common) in listOf(0 to GamepadAxis.LeftX, 1 to GamepadAxis.LeftY,
                11 to GamepadAxis.RightX, 14 to GamepadAxis.RightY,
                17 to GamepadAxis.LeftTrigger, 18 to GamepadAxis.RightTrigger)) {
                val v = if (native == 17) maxOf(axis(17), axis(23)).coerceIn(0f, 1f)
                    else if (native == 18) maxOf(axis(18), axis(22)).coerceIn(0f, 1f) else axis(native)
                emit(InputEvent.Axis(id, common, v))
            }
            for ((button, down) in listOf(GamepadButton.DpadLeft to (axis(15) < -.5f),
                GamepadButton.DpadRight to (axis(15) > .5f), GamepadButton.DpadUp to (axis(16) < -.5f),
                GamepadButton.DpadDown to (axis(16) > .5f))) emit(InputEvent.Button(id, button, down))
            value.axes.forEach { (index, v) -> emit(InputEvent.JoystickAxis(id, index, v)) }
            return handled
        }
        val action = value.action and 0xff
        val index = value.action ushr 8
        val trackpad = value.source and 0x100008 == 0x100008
        val mouse = value.source and 0x2002 == 0x2002
        val kind = when { trackpad -> PointerKind.Trackpad; mouse -> PointerKind.Mouse
            value.pointers.any { it.tool == 2 || it.tool == 4 } -> PointerKind.Pen; else -> PointerKind.Touch }
        val id = device(value.device, when (kind) { PointerKind.Mouse -> DeviceKind.Mouse
            PointerKind.Trackpad -> DeviceKind.Trackpad; PointerKind.Pen -> DeviceKind.Pen; else -> DeviceKind.Touch })
        fun event(p: AndroidPointer, a: PointerAction, button: PointerButton = PointerButton.Primary) =
            InputEvent.Pointer(id, p.id, kind, a, p.x / scale, p.y / scale, button,
                p.pressure.coerceIn(0f, 1f), KeyMaps.androidModifiers(value.meta))
        if (action == 3) {
            contacts.filterKeys { it.first == id }.values.toList().forEach {
                emit(it.copy(action = PointerAction.Cancel, button = PointerButton.Primary))
            }
            contacts.keys.removeAll { it.first == id }; mouseButtons.remove(id)
            return handled
        }
        val pointer = value.pointers.getOrNull(if (action == 5 || action == 6) index else 0) ?: return false
        if (action == 8) {
            emit(InputEvent.Scroll(id, pointer.x / scale, pointer.y / scale,
                value.axes[10] ?: 0f, -(value.axes[9] ?: 0f), ScrollUnit.Line,
                trackpad = trackpad, modifiers = KeyMaps.androidModifiers(value.meta)))
            return handled
        }
        if (mouse || trackpad) {
            val previous = mouseButtons[id] ?: 0
            val next = if (action == 1) 0 else value.buttons
            for ((mask, button) in listOf(1 to PointerButton.Primary, 2 to PointerButton.Secondary,
                4 to PointerButton.Middle, 8 to PointerButton.Back, 16 to PointerButton.Forward)) {
                if ((previous xor next) and mask != 0) {
                    val e = event(pointer, if (next and mask != 0) PointerAction.Down else PointerAction.Up, button)
                    if (e.action == PointerAction.Down) contacts[id to pointer.id] = e
                    emit(e)
                }
            }
            mouseButtons[id] = next
            if (next == 0) contacts.remove(id to pointer.id)
            if (action == 2 || action == 7 || action == 9) emit(event(pointer,
                if (next == 0) PointerAction.Hover else PointerAction.Move))
            if (action == 10) emit(event(pointer, PointerAction.Exit))
        } else when (action) {
            0, 5 -> { val e = event(pointer, PointerAction.Down); contacts[id to pointer.id] = e; emit(e) }
            1, 6 -> { contacts.remove(id to pointer.id); emit(event(pointer, PointerAction.Up)) }
            2 -> value.pointers.forEach { p -> val e = event(p, PointerAction.Move)
                if (id to p.id in contacts) contacts[id to p.id] = e; emit(e) }
            7, 9 -> emit(event(pointer, PointerAction.Hover))
            10 -> emit(event(pointer, PointerAction.Exit))
        }
        return handled
    }
}
