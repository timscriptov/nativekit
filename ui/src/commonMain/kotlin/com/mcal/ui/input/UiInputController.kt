package com.mcal.ui.input

import com.mcal.input.*
import com.mcal.input.Key as HardwareKey
import com.mcal.ui.runtime.UiScene

public enum class PrimaryModifier { Control, Meta }
/** One subscription per UI owner; platform adapters deliver device events to the shared dispatcher. */
public class UiInputController(private val scene:UiScene,input:InputDispatcher,private val onBack:()->Unit={},private val onForward:()->Unit={},private val primary:PrimaryModifier=PrimaryModifier.Control,priority:Int=0):AutoCloseable {
 private val gamepad=UiGamepadNavigator(scene,onBack)
 private val pointers=mutableMapOf<Pair<DeviceId,Long>,Int>();private var nextPointer=0
 private var leftX=0f;private var leftY=0f
 private var gamepadDevice:DeviceId?=null
 private var activationKey:Pair<DeviceId,HardwareKey>?=null
 private val subscription=input.listen(priority,::handle)
 public val needsFrame:Boolean get()=gamepad.active
 public fun update(seconds:Float):Boolean=gamepad.update(seconds)
 private fun handle(event:InputEvent):Boolean=when(event){
  is InputEvent.Keyboard->keyboard(event)
  is InputEvent.Pointer->{
   val key=event.device to event.id
   if(event.button==PointerButton.Secondary && event.action==PointerAction.Down)scene.contextMenuAt(event.x,event.y)
   else if(event.button==PointerButton.Back && event.action==PointerAction.Down){onBack();true}
   else if(event.button==PointerButton.Forward && event.action==PointerAction.Down){onForward();true}
   else if(event.button!=PointerButton.Primary)false
   else when(event.action){
    PointerAction.Down->{val id=++nextPointer;val handled=scene.pointerDown(id,event.x,event.y,if(event.kind==PointerKind.Touch)UiInputMode.Touch else UiInputMode.Pointer);if(handled && scene.isPointerActive)pointers[key]=id;handled}
    PointerAction.Move->pointers[key]?.let{scene.pointerMove(it,event.x,event.y)} ?: run{scene.pointerHover(event.x,event.y);false}
    PointerAction.Up->pointers.remove(key)?.let{scene.pointerUp(it,event.x,event.y)} ?: false
    PointerAction.Cancel->{if(pointers.remove(key)!=null)scene.cancelPointer();false}
    PointerAction.Hover->{scene.pointerHover(event.x,event.y);false}
    PointerAction.Exit->{scene.pointerExit();false}
   }
  }
  is InputEvent.Scroll->{if(event.phase==ScrollPhase.End)scene.finishScroll();val (dx,dy)=event.pixels(40f,scene.windowSize.width,scene.windowSize.height);if(event.modifiers.shift && dx==0f)scene.scrollAt(event.x,event.y,dy,0f,event.trackpad)else scene.scrollAt(event.x,event.y,dx,dy,event.trackpad)}
  is InputEvent.Text->{scene.preeditText(null);scene.typeText(event.text)}
  is InputEvent.Preedit->scene.preeditText(event.text,event.caret)
  is InputEvent.Button->button(event.button)?.let{if(event.down)useGamepad(event.device);if(gamepadDevice==event.device)gamepad.button(it,event.down)else false} ?: false
  is InputEvent.Axis->{if(kotlin.math.abs(event.value)>.2f)useGamepad(event.device);if(gamepadDevice==event.device)when(event.axis){GamepadAxis.LeftX->{leftX=event.value;gamepad.leftStick(leftX,leftY)};GamepadAxis.LeftY->{leftY=event.value;gamepad.leftStick(leftX,leftY)};GamepadAxis.RightY->gamepad.rightStick(event.value);else->Unit};false}
  is InputEvent.Focus->{if(!event.focused)reset();false}
  is InputEvent.Disconnected->{if(gamepadDevice==event.device){gamepad.reset();gamepadDevice=null;leftX=0f;leftY=0f};false}
  else->false
 }
 private fun keyboard(event:InputEvent.Keyboard):Boolean {
  if(event.action==KeyAction.Up){if(activationKey==(event.device to event.key)){activationKey=null;scene.releaseKey()};return false}
  if(event.textInputOwnsEditing && event.key !in setOf(HardwareKey.Tab,HardwareKey.Escape))return false
  if(event.action==KeyAction.Repeat && event.key in setOf(HardwareKey.Enter,HardwareKey.Space,HardwareKey.Escape))return true
  val command=if(primary==PrimaryModifier.Meta)event.modifiers.meta else event.modifiers.control
  if(command){
   val action=when(event.key){HardwareKey.A->UiTextAction.SelectAll;HardwareKey.C->UiTextAction.Copy;HardwareKey.X->UiTextAction.Cut;HardwareKey.V->UiTextAction.Paste;else->null}
   if(action!=null && scene.performTextAction(action))return true
   if(event.key==HardwareKey.Tab)return scene.selectAdjacentTab(!event.modifiers.shift,UiInputMode.Keyboard)
  }
  val key=when(event.key){HardwareKey.Tab->UiKey.Tab;HardwareKey.Enter->UiKey.Enter;HardwareKey.Space->UiKey.Space;HardwareKey.Left->UiKey.Left;HardwareKey.Right->UiKey.Right;HardwareKey.Up->UiKey.Up;HardwareKey.Down->UiKey.Down;HardwareKey.Home->UiKey.Home;HardwareKey.End->UiKey.End;HardwareKey.Backspace->UiKey.Backspace;HardwareKey.Delete->UiKey.Delete;HardwareKey.Escape->UiKey.Escape;else->null} ?: return false
  if(key==UiKey.Enter || key==UiKey.Space)activationKey=event.device to event.key
  if(scene.key(key,event.modifiers.shift,command,UiInputMode.Keyboard)){if(key==UiKey.Tab)scene.requestKeyboard();return true}
  if(key==UiKey.Escape){onBack();return true}
  return false
 }
 private fun button(value:GamepadButton):UiGamepadAction?=when(value){GamepadButton.A->UiGamepadAction.Confirm;GamepadButton.B,GamepadButton.Back->UiGamepadAction.Back;GamepadButton.DpadUp->UiGamepadAction.Up;GamepadButton.DpadDown->UiGamepadAction.Down;GamepadButton.DpadLeft->UiGamepadAction.Left;GamepadButton.DpadRight->UiGamepadAction.Right;GamepadButton.LeftShoulder->UiGamepadAction.PreviousTab;GamepadButton.RightShoulder->UiGamepadAction.NextTab;else->null}
 private fun useGamepad(device:DeviceId){if(gamepadDevice!=device){gamepad.reset();leftX=0f;leftY=0f;gamepadDevice=device}}
 private fun reset(){gamepad.reset();gamepadDevice=null;activationKey=null;leftX=0f;leftY=0f;pointers.clear();scene.preeditText(null);scene.cancelPointer();scene.releaseKey()}
 override fun close(){subscription.close();reset()}
}
