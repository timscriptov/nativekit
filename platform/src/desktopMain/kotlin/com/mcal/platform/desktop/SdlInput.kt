@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.desktop

import com.mcal.input.*
import com.mcal.platform.sdl.*
import com.mcal.ui.geometry.UiRect
import com.mcal.ui.input.*
import com.mcal.ui.runtime.UiScene
import kotlinx.cinterop.*

internal class SdlTextInput(private val sdl: Sdl) : UiTextInput {
    private var requested = false
    private var active = false
    private var started = false
    fun active(value: Boolean) { active = value; update() }
    private fun update() {
        val next = requested && active
        if (next == started) return
        started = next
        if (next) sdl.startText() else sdl.stopText()
    }
    override fun open(key: String, text: String, bounds: UiRect) {
        requested = true
        memScoped {
            val rect = alloc<nk_sdl_rect>()
            rect.x = bounds.x.toInt(); rect.y = bounds.y.toInt()
            rect.w = bounds.width.toInt().coerceAtLeast(1); rect.h = bounds.height.toInt().coerceAtLeast(1)
            sdl.textRect(rect.ptr)
        }
        update()
    }
    override fun close() { requested = false; update() }
    override fun clipboard(): String? = sdl.clipboard()?.let { try { it.toKString() } finally { sdl.free(it) } }
    override fun setClipboard(text: String) { memScoped { check(sdl.setClipboard(text.cstr.ptr) == 0) { sdl.message() } } }
}

internal class SdlInput(private val sdl: Sdl, private val input: InputDispatcher, private val scene: UiScene,
    private val dropFile: (String) -> Unit) : AutoCloseable {
    private data class Pad(val handle: COpaquePointer, val controller: Boolean)
    private val pads = mutableMapOf<Int, Pad>()
    private val keyboard = DeviceId(1)
    private var focused = false
    private var scrollEnd = 0L
    private val mouseButtons = mutableSetOf<Pair<UInt, Int>>()
    init {
        input.dispatch(InputEvent.Connected(InputDevice(keyboard, "Keyboard", DeviceKind.Keyboard)))
        input.dispatch(InputEvent.Connected(InputDevice(mouse(0u), "Pointer", DeviceKind.Mouse)))
        for (index in 0 until sdl.joystickCount()) connect(index)
    }
    private fun mouse(id: UInt) = DeviceId(0x100000000L + id.toLong())
    private fun pad(id: Int) = DeviceId(0x200000000L + id.toLong())
    private fun connect(index: Int) {
        val id = sdl.joystickId(index)
        if (id < 0 || id in pads) return
        val controller = sdl.isController(index) != 0
        val handle = (if (controller) sdl.openController(index) else sdl.openJoystick(index)) ?: return
        pads[id] = Pad(handle, controller)
        val name = (if (controller) sdl.controllerName(handle) else sdl.joystickName(handle))?.toKString() ?: "Controller"
        input.dispatch(InputEvent.Connected(InputDevice(pad(id), name, if (controller) DeviceKind.Gamepad else DeviceKind.Joystick)))
    }
    private fun disconnect(id: Int) {
        val item = pads.remove(id) ?: return
        try { input.dispatch(InputEvent.Disconnected(pad(id))) }
        finally { if (item.controller) sdl.closeController(item.handle) else sdl.closeJoystick(item.handle) }
    }
    fun focus(value: Boolean) {
        if (focused == value) return
        focused = value
        input.dispatch(InputEvent.Focus(value))
        if (!value) {
            input.dispatch(InputEvent.Preedit(keyboard, null))
            mouseButtons.clear()
            sdl.captureMouse(0); scene.pointerExit(); scene.finishScroll(); scrollEnd = 0
        }
    }
    fun tick(now: Long) {
        if (scrollEnd != 0L && now >= scrollEnd) { scrollEnd = 0; scene.finishScroll() }
    }
    fun event(event: nk_sdl_event, width: Float, height: Float, now: Long) {
        // Extended IME and drop events carry an SDL allocation even if the window lost focus.
        if (event.type == 0x305u) {
            try { if (focused) {
                val text = event.editExt.text?.toKString().orEmpty()
                input.dispatch(InputEvent.Preedit(keyboard, text, utf16Offset(text, event.editExt.start)))
            } } finally { sdl.free(event.editExt.text) }
            return
        }
        if (event.type == 0x1000u || event.type == 0x1001u) {
            try { if (event.type == 0x1000u) event.drop.file?.let { dropFile(it.toKString()) } }
            finally { sdl.free(event.drop.file) }
            return
        }
        when (event.type) {
            0x605u, 0x653u -> { connect(event.cdevice.which); return }
            0x606u, 0x654u -> { disconnect(event.cdevice.which); return }
        }
        if (!focused) return
        val mods = KeyMaps.sdlModifiers(sdl.modifiers())
        when (event.type) {
            0x300u, 0x301u -> input.dispatch(InputEvent.Keyboard(keyboard,
                KeyMaps.sdlScanCode(event.key.keysym.scancode), if (event.type == 0x301u) KeyAction.Up else KeyAction.Down,
                KeyMaps.sdlModifiers(event.key.keysym.mod.toInt()), event.key.keysym.scancode))
            0x303u -> input.dispatch(InputEvent.Text(keyboard, event.text.text.toKString()))
            0x302u -> {
                val text = event.edit.text.toKString()
                input.dispatch(InputEvent.Preedit(keyboard, text, utf16Offset(text, event.edit.start)))
            }
            0x401u, 0x402u -> if (event.button.which != UInt.MAX_VALUE) {
                KeyMaps.sdlPointerButton(event.button.button.toInt())?.let {
                    val key = event.button.which to event.button.button.toInt()
                    if (event.type == 0x401u) mouseButtons.add(key) else mouseButtons.remove(key)
                    sdl.captureMouse(if (mouseButtons.isNotEmpty()) 1 else 0)
                    input.dispatch(InputEvent.Pointer(mouse(event.button.which), 0, PointerKind.Mouse,
                        if (event.type == 0x401u) PointerAction.Down else PointerAction.Up,
                        event.button.x.toFloat(), event.button.y.toFloat(), it, modifiers = mods))
                }
            }
            0x400u -> if (event.motion.which != UInt.MAX_VALUE) input.dispatch(InputEvent.Pointer(mouse(event.motion.which),
                0, PointerKind.Mouse, if (event.motion.state != 0u) PointerAction.Move else PointerAction.Hover,
                event.motion.x.toFloat(), event.motion.y.toFloat(), modifiers = mods))
            0x403u -> if (event.wheel.which != UInt.MAX_VALUE) memScoped {
                val x = alloc<IntVar>(); val y = alloc<IntVar>(); sdl.mouse(x.ptr, y.ptr)
                val direction = if (event.wheel.direction == 1u) -1f else 1f
                val precise = event.wheel.preciseX != event.wheel.x.toFloat() || event.wheel.preciseY != event.wheel.y.toFloat()
                input.dispatch(InputEvent.Scroll(mouse(event.wheel.which), x.value.toFloat(), y.value.toFloat(),
                    event.wheel.preciseX * direction, -event.wheel.preciseY * direction, ScrollUnit.Line,
                    trackpad = precise, modifiers = mods))
                scrollEnd = now + 120
            }
            0x700u, 0x701u, 0x702u -> if (event.touch.touchId != -1L) {
                input.dispatch(InputEvent.Pointer(DeviceId(0x300000000L xor event.touch.touchId), event.touch.fingerId,
                    PointerKind.Touch, when (event.type) { 0x700u -> PointerAction.Down; 0x701u -> PointerAction.Up; else -> PointerAction.Move },
                    event.touch.x * width, event.touch.y * height, pressure = event.touch.pressure, modifiers = mods))
            }
            0x651u, 0x652u -> if (pads[event.cbutton.which]?.controller == true) KeyMaps.sdlButton(event.cbutton.button.toInt())?.let {
                input.dispatch(InputEvent.Button(pad(event.cbutton.which), it, event.type == 0x651u))
            }
            0x650u -> if (pads[event.caxis.which]?.controller == true) KeyMaps.sdlAxis(event.caxis.axis.toInt())?.let {
                input.dispatch(InputEvent.Axis(pad(event.caxis.which), it, KeyMaps.signedAxis(event.caxis.value.toInt())))
            }
            0x603u, 0x604u -> if (pads[event.cbutton.which]?.controller == false)
                input.dispatch(InputEvent.JoystickButton(pad(event.cbutton.which), event.cbutton.button.toInt(), event.type == 0x603u))
            0x600u -> if (pads[event.caxis.which]?.controller == false)
                input.dispatch(InputEvent.JoystickAxis(pad(event.caxis.which), event.caxis.axis.toInt(), KeyMaps.signedAxis(event.caxis.value.toInt())))
        }
    }
    override fun close() { focus(false); pads.keys.toList().forEach(::disconnect) }
}

internal fun utf16Offset(text: String, points: Int): Int {
    var offset = 0; var left = points.coerceAtLeast(0)
    while (offset < text.length && left-- > 0) {
        val first = text[offset++]
        if (first.isHighSurrogate() && offset < text.length && text[offset].isLowSurrogate()) offset++
    }
    return offset
}
