package com.mcal.input
import kotlin.test.*
class InputTest {
 @Test fun losing_focus_releases_held_input_before_callbacks_and_does_not_replay_stale_press(){
  val input=InputDispatcher();val device=DeviceId(1);val events=mutableListOf<InputEvent>()
  input.listen{events+=it;false}
  input.dispatch(InputEvent.Keyboard(device,Key.A,KeyAction.Down));input.dispatch(InputEvent.Keyboard(device,Key.A,KeyAction.Down))
  assertEquals(KeyAction.Repeat,(events.last() as InputEvent.Keyboard).action)
  input.dispatch(InputEvent.Pointer(device,7,PointerKind.Mouse,PointerAction.Down,10f,20f))
  input.dispatch(InputEvent.Button(device,GamepadButton.A,true));input.dispatch(InputEvent.Axis(device,GamepadAxis.LeftX,1f))
  input.dispatch(InputEvent.Focus(false));assertTrue(input.pressedKeys(device).isEmpty())
  assertTrue(events.any{it is InputEvent.Keyboard && it.action==KeyAction.Up})
  assertTrue(events.any{it is InputEvent.Pointer && it.action==PointerAction.Cancel})
  assertTrue(events.any{it is InputEvent.Button && !it.down});assertTrue(events.any{it is InputEvent.Axis && it.value==0f})
  input.dispatch(InputEvent.Keyboard(device,Key.A,KeyAction.Down));assertEquals(KeyAction.Down,(events.last() as InputEvent.Keyboard).action)
  input.close();input.close()
 }
 @Test fun hot_unplug_clears_only_the_removed_device_and_listener_scopes_are_ordered(){
  val input=InputDispatcher();val first=DeviceId(1);val second=DeviceId(2);val calls=mutableListOf<String>()
  input.listen{calls+="fallback";false};val modal=input.listen(10){calls+="modal";true}
  input.dispatch(InputEvent.Keyboard(first,Key.Enter,KeyAction.Down));assertEquals(listOf("modal"),calls)
  modal.close();calls.clear();input.dispatch(InputEvent.Keyboard(second,Key.A,KeyAction.Down));assertEquals(listOf("fallback"),calls)
  input.dispatch(InputEvent.Disconnected(first));assertEquals(setOf(Key.A),input.pressedKeys(second));assertTrue(input.pressedKeys(first).isEmpty());input.close()
 }
 @Test fun trackpads_keep_pixel_precision_and_controller_axes_are_normalized(){
  val event=InputEvent.Scroll(DeviceId(2),10f,20f,.25f,-.5f,trackpad=true)
  assertEquals(.25f to -.5f,event.pixels(40f,500f,800f))
  assertEquals(10f to -20f,event.copy(unit=ScrollUnit.Line).pixels(40f,500f,800f))
  assertEquals(-1f,KeyMaps.signedAxis(-32768));assertEquals(1f,KeyMaps.signedAxis(32767))
  assertEquals(Key.C,KeyMaps.sdlScanCode(6));assertEquals(Key.C,KeyMaps.windowsVirtualKey(0x43));assertEquals(Key.C,KeyMaps.androidKeyCode(31));assertEquals(Key.C,KeyMaps.browserCode("KeyC"))
 }
 @Test fun gamepad_stick_hysteresis_repeat_and_reset_are_independent_of_platform_timing(){
  val actions=mutableListOf<NavigationAction>();var scrolled=0f
  val pad=GamepadNavigation({actions+=it;true},{scrolled+=it;true})
  pad.leftStick(.6f,0f);pad.leftStick(.4f,0f);assertEquals(listOf(NavigationAction.Right),actions)
  repeat(4){pad.update(.1f)};assertEquals(2,actions.size)
  pad.leftStick(.3f,0f);pad.rightStick(1f);pad.update(.1f);assertEquals(60f,scrolled)
  pad.reset();assertFalse(pad.active);repeat(10){pad.update(.1f)};assertEquals(2,actions.size);assertEquals(60f,scrolled)
 }
}
