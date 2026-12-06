package com.mcal.ui

import com.mcal.input.*
import com.mcal.input.Key as HardwareKey
import com.mcal.ui.input.UiInputController
import com.mcal.ui.platform.testTag
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.UiScene
import kotlin.test.*

class InputControllerTest {
    @Test fun escapeReachesItsOwnerOncePerPressAndDisposalRemovesTheHandler() {
        val input = InputDispatcher()
        val scene = UiScene(UiTextMeasurer { _, _ -> 10f })
        scene.prepare(300f, 200f)
        var backs = 0
        val controller = UiInputController(scene, input, onBack = { backs++ })
        val device = DeviceId(1)
        input.dispatch(InputEvent.Keyboard(device, HardwareKey.Escape, KeyAction.Down))
        input.dispatch(InputEvent.Keyboard(device, HardwareKey.Escape, KeyAction.Down))
        assertEquals(1, backs)
        input.dispatch(InputEvent.Keyboard(device, HardwareKey.Escape, KeyAction.Up))
        input.dispatch(InputEvent.Keyboard(device, HardwareKey.Escape, KeyAction.Down))
        assertEquals(2, backs)
        controller.close()
        input.dispatch(InputEvent.Keyboard(device, HardwareKey.Escape, KeyAction.Up))
        input.dispatch(InputEvent.Keyboard(device, HardwareKey.Escape, KeyAction.Down))
        assertEquals(2, backs)
        input.close()
    }
    @Test fun keyboardAndPointerUseTheSameControlsAndDisposeReleasesPressedState() {
        val input = InputDispatcher()
        val scene = UiScene(UiTextMeasurer { _, _ -> 10f })
        var clicks = 0
        scene.setContent {
            Button({ clicks++ }, Modifier.width(160f).height(48f).testTag("button")) { Text("Go") }
        }
        scene.prepare(300f, 200f)
        val controller = UiInputController(scene, input)
        val keyboard = DeviceId(1)
        input.dispatch(InputEvent.Keyboard(keyboard, HardwareKey.Tab, KeyAction.Down))
        input.dispatch(InputEvent.Keyboard(keyboard, HardwareKey.Tab, KeyAction.Up))
        assertEquals("button", scene.focusedKey)
        input.dispatch(InputEvent.Keyboard(keyboard, HardwareKey.Enter, KeyAction.Down))
        input.dispatch(InputEvent.Keyboard(keyboard, HardwareKey.Enter, KeyAction.Down))
        assertEquals(1, clicks)
        assertTrue(scene.interactionState("button").pressed)
        input.dispatch(InputEvent.Keyboard(DeviceId(99), HardwareKey.Shift, KeyAction.Up))
        assertTrue(scene.interactionState("button").pressed)
        input.dispatch(InputEvent.Focus(false))
        assertFalse(scene.interactionState("button").pressed)
        val mouse = DeviceId(2)
        input.dispatch(InputEvent.Pointer(mouse, 0, PointerKind.Mouse, PointerAction.Down, 20f, 20f))
        val secondMouse = DeviceId(3)
        input.dispatch(InputEvent.Pointer(secondMouse, 0, PointerKind.Mouse, PointerAction.Down, 20f, 20f))
        input.dispatch(InputEvent.Disconnected(secondMouse))
        input.dispatch(InputEvent.Pointer(mouse, 0, PointerKind.Mouse, PointerAction.Up, 20f, 20f))
        assertEquals(2, clicks)
        controller.close()
        input.dispatch(InputEvent.Keyboard(keyboard, HardwareKey.Enter, KeyAction.Down))
        assertEquals(2, clicks)
        input.close()
    }

    @Test fun fractionalTrackpadAxesScrollTheirRespectiveNestedContainers() {
        val input = InputDispatcher()
        val scene = UiScene(UiTextMeasurer { _, _ -> 10f })
        scene.setContent {
            ScrollColumn(Modifier.width(200f).height(180f)) {
                LazyRow(Modifier.width(200f).height(100f), gap = 0f) {
                    item { Spacer(Modifier.width(100f).height(50f)) }
                    item { Text("Target", Modifier.width(300f).height(50f).testTag("target")) }
                }
                Spacer(Modifier.height(600f))
            }
        }
        scene.prepare(300f, 200f)
        val controller = UiInputController(scene, input)
        val before = assertNotNull(scene.bounds("target"))
        input.dispatch(InputEvent.Scroll(DeviceId(2), 50f, 50f, .25f, .5f, trackpad = true))
        scene.prepare(300f, 200f)
        val after = assertNotNull(scene.bounds("target"))
        assertEquals(before.x - .25f, after.x)
        assertEquals(before.y - .5f, after.y)
        controller.close()
        input.close()
    }
}
