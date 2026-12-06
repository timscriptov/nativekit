package com.mcal.platform

import com.mcal.input.*
import kotlin.test.*

class AndroidInputTest {
    private val events = mutableListOf<InputEvent>()
    private val dispatcher = InputDispatcher().apply { listen { events += it; true } }
    private val driver = AndroidInputTranslator(dispatcher).apply { scale = 2f }
    private fun pointer(id: Long = 1, x: Float = 40f, y: Float = 80f) = AndroidPointer(id, x, y, .7f, 1)
    private fun motion(action: Int, pointers: List<AndroidPointer> = listOf(pointer()), source: Int = 0x1002,
        buttons: Int = 0, axes: Map<Int, Float> = emptyMap()) =
        driver.motion(AndroidMotion(9, source, action, buttons, 0, pointers, axes))

    @Test fun multitouchCancelsEveryContactWithoutReleasingAnotherDevicesKeys() {
        driver.key(4, 0x101, 29, 0, 0, 7, 0)
        motion(0)
        motion(5 or (1 shl 8), listOf(pointer(), pointer(2)))
        motion(2, listOf(pointer(x = 60f), pointer(2, y = 100f)))
        motion(3)
        val cancelled = events.filterIsInstance<InputEvent.Pointer>().filter { it.action == PointerAction.Cancel }
        assertEquals(setOf(1L, 2L), cancelled.map { it.id }.toSet())
        assertEquals(30f, cancelled.first { it.id == 1L }.x)
        assertEquals(50f, cancelled.first { it.id == 2L }.y)
        assertEquals(setOf(Key.A), dispatcher.pressedKeys(DeviceId(4)))
    }
    @Test fun mouseChordTransitionsDoNotDuplicatePressesAndCancelReleasesUiCapture() {
        motion(0, source = 0x2002, buttons = 1)
        motion(11, source = 0x2002, buttons = 3)
        motion(2, source = 0x2002, buttons = 3)
        motion(12, source = 0x2002, buttons = 1)
        motion(3, source = 0x2002)
        val values = events.filterIsInstance<InputEvent.Pointer>()
        assertEquals(2, values.count { it.action == PointerAction.Down })
        assertEquals(PointerButton.Secondary, values.single { it.action == PointerAction.Up }.button)
        assertEquals(PointerButton.Primary, values.last().button)
        assertEquals(PointerAction.Cancel, values.last().action)
        events.clear(); driver.focus(false)
        assertTrue(events.filterIsInstance<InputEvent.Pointer>().isEmpty())
    }
    @Test fun wheelKeepsLineUnitsCoordinatesAndTrackpadIdentity() {
        motion(8, source = 0x100008, axes = mapOf(9 to 2f, 10 to -.5f))
        val value = events.filterIsInstance<InputEvent.Scroll>().single()
        assertEquals(20f, value.x); assertEquals(40f, value.y)
        assertEquals(-2f, value.dy); assertEquals(-.5f, value.dx)
        assertEquals(ScrollUnit.Line, value.unit); assertTrue(value.trackpad)
    }
    @Test fun physicalKeysRepeatModifiersBackAndFocusLossAreNormalized() {
        driver.key(4, 0x101, 29, 0, 0x1041, 7, 0)
        driver.key(4, 0x101, 29, 0, 0x1041, 7, 1)
        driver.key(4, 0x101, 4, 0, 0, 8, 0)
        driver.focus(false)
        val keys = events.filterIsInstance<InputEvent.Keyboard>()
        assertEquals(Modifiers(shift = true, control = true), keys[0].modifiers)
        assertEquals(KeyAction.Repeat, keys[1].action)
        assertEquals(Key.Escape, keys[2].key)
        assertEquals(setOf(Key.A, Key.Escape), keys.filter { it.action == KeyAction.Up }.map { it.key }.toSet())
        assertTrue(dispatcher.pressedKeys(DeviceId(4)).isEmpty())
    }
    @Test fun controllerAliasesAndHatAreReleasedOnDisconnect() {
        driver.key(9, 0x401, 96, 0, 0, 0, 0)
        driver.key(9, 0x401, 188, 0, 0, 0, 0)
        motion(2, source = 0x1000010, axes = mapOf(0 to .4f, 15 to -1f, 17 to 0f, 23 to .8f))
        assertTrue(events.filterIsInstance<InputEvent.Button>().any { it.button == GamepadButton.DpadLeft && it.down })
        assertEquals(.8f, events.filterIsInstance<InputEvent.Axis>().last { it.axis == GamepadAxis.LeftTrigger }.value)
        driver.disconnect(9)
        assertTrue(events.filterIsInstance<InputEvent.Button>().any { it.button == GamepadButton.A && !it.down })
        assertTrue(events.filterIsInstance<InputEvent.JoystickButton>().any { it.index == 0 && !it.down })
        assertTrue(dispatcher.connectedDevices.isEmpty())
    }
}
