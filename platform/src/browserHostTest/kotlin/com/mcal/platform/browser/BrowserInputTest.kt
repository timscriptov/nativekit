@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.platform.browser

import com.mcal.input.*
import com.mcal.input.browser.BrowserInput
import kotlinx.browser.document
import kotlin.js.*
import kotlin.test.*

private fun chord(root: String, type: String, button: Int, buttons: Int): Unit = js("""{
    document.getElementById(root).dispatchEvent(new PointerEvent(type,{bubbles:true,cancelable:true,
        pointerId:41,pointerType:'mouse',button,buttons,clientX:12,clientY:18}));
}""")
private fun key(root: String, type: String): Unit = js("""{
    document.getElementById(root).dispatchEvent(new KeyboardEvent(type,{bubbles:true,code:'KeyA',key:'a'}));
}""")
private external interface PadFixture : JsAny { fun press(); fun disconnect(); fun restore() }
private fun padFixture(): PadFixture = js("""{
    const original=navigator.getGamepads;
    const pad={index:12,id:'NativeKit test pad',connected:true,mapping:'standard',axes:[.2,-.4,.6,-.8],
        buttons:Array.from({length:18},()=>({pressed:false,value:0}))};
    Object.defineProperty(navigator,'getGamepads',{configurable:true,value:()=>pad.connected?[pad]:[]});
    return {press(){pad.buttons[0]={pressed:true,value:1};pad.buttons[6]={pressed:true,value:.7};},
        disconnect(){pad.connected=false;},restore(){Object.defineProperty(navigator,'getGamepads',{configurable:true,value:original});}};
}""")
class BrowserInputTest {
    @Test fun mouseChordFocusAndControllerDisconnectReleaseTheirOwnState() {
        val root = document.createElement("div"); root.id = "nativekit-input-test"
        root.setAttribute("style", "position:fixed;left:0;top:0;width:100px;height:100px")
        document.body!!.appendChild(root)
        val events = mutableListOf<InputEvent>(); val dispatcher = InputDispatcher()
        dispatcher.listen { events += it; false }
        val pad = padFixture()
        val binding = BrowserInput.bind(root.id, dispatcher)
        try {
            chord(root.id, "pointerdown", 0, 1)
            chord(root.id, "pointermove", 2, 3)
            chord(root.id, "pointermove", 2, 1)
            chord(root.id, "pointerup", 0, 0)
            val buttons = events.filterIsInstance<InputEvent.Pointer>().filter { it.action == PointerAction.Down || it.action == PointerAction.Up }
            assertEquals(listOf(PointerButton.Primary, PointerButton.Secondary, PointerButton.Secondary, PointerButton.Primary), buttons.map { it.button })
            assertEquals(listOf(PointerAction.Down, PointerAction.Down, PointerAction.Up, PointerAction.Up), buttons.map { it.action })
            assertEquals(12f, buttons.first().x); assertEquals(18f, buttons.first().y)
            key(root.id, "keydown")
            val keyboard = events.filterIsInstance<InputEvent.Keyboard>().last().device
            assertEquals(setOf(Key.A), dispatcher.pressedKeys(keyboard))
            binding.focus(false); assertTrue(dispatcher.pressedKeys(keyboard).isEmpty())
            binding.focus(true); binding.pollGamepads(); pad.press(); binding.pollGamepads()
            val gamepad = dispatcher.connectedDevices.single { it.kind == DeviceKind.Gamepad }.id
            assertTrue(events.filterIsInstance<InputEvent.Button>().any { it.device == gamepad && it.button == GamepadButton.A && it.down })
            assertEquals(.7f, events.filterIsInstance<InputEvent.Axis>().last { it.axis == GamepadAxis.LeftTrigger }.value)
            assertEquals(.6f, events.filterIsInstance<InputEvent.Axis>().last { it.axis == GamepadAxis.RightX }.value)
            pad.disconnect(); binding.pollGamepads()
            assertTrue(events.filterIsInstance<InputEvent.Button>().any { it.device == gamepad && it.button == GamepadButton.A && !it.down })
            assertTrue(dispatcher.connectedDevices.none { it.id == gamepad })
        } finally { binding.close(); dispatcher.close(); pad.restore(); root.remove() }
    }
}
