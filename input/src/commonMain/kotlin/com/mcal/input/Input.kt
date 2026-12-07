package com.mcal.input

public data class DeviceId(public val value:Long)
public enum class DeviceKind { Keyboard, Mouse, Trackpad, Touch, Pen, Gamepad, Joystick }
public data class InputDevice(public val id:DeviceId,public val name:String,public val kind:DeviceKind,public val vendor:Int=0,public val product:Int=0)
public enum class InputMode { Touch, Pointer, Keyboard, Gamepad }
public enum class Key { Unknown,Tab,Enter,Space,Left,Right,Up,Down,Home,End,PageUp,PageDown,Backspace,Delete,Insert,Escape,Shift,Control,Alt,Meta,CapsLock,NumLock,A,B,C,D,E,F,G,H,I,J,K,L,M,N,O,P,Q,R,S,T,U,V,W,X,Y,Z,Digit0,Digit1,Digit2,Digit3,Digit4,Digit5,Digit6,Digit7,Digit8,Digit9,F1,F2,F3,F4,F5,F6,F7,F8,F9,F10,F11,F12 }
public enum class KeyAction { Down, Up, Repeat }
public data class Modifiers(public val shift:Boolean=false,public val control:Boolean=false,public val alt:Boolean=false,public val meta:Boolean=false)
public enum class PointerKind { Mouse, Trackpad, Touch, Pen }
public enum class PointerAction { Down, Move, Up, Cancel, Hover, Exit }
public enum class PointerButton { Primary, Secondary, Middle, Back, Forward }
public enum class ScrollUnit { Pixel, Line, Page }
public enum class ScrollPhase { Begin, Update, End, Momentum }
public enum class GamepadButton { A,B,X,Y,Back,Guide,Start,LeftStick,RightStick,LeftShoulder,RightShoulder,DpadUp,DpadDown,DpadLeft,DpadRight,Misc,Paddle1,Paddle2,Paddle3,Paddle4,Touchpad }
public enum class GamepadAxis { LeftX, LeftY, RightX, RightY, LeftTrigger, RightTrigger }
public sealed interface InputEvent {
 public val device:DeviceId
 public data class Keyboard(override val device:DeviceId,public val key:Key,public val action:KeyAction,public val modifiers:Modifiers=Modifiers(),public val nativeScanCode:Int=0,public val textInputOwnsEditing:Boolean=false):InputEvent
 public data class Pointer(override val device:DeviceId,public val id:Long,public val kind:PointerKind,public val action:PointerAction,public val x:Float,public val y:Float,public val button:PointerButton=PointerButton.Primary,public val pressure:Float=0f,public val modifiers:Modifiers=Modifiers()):InputEvent
 public data class Scroll(override val device:DeviceId,public val x:Float,public val y:Float,public val dx:Float,public val dy:Float,public val unit:ScrollUnit=ScrollUnit.Pixel,public val phase:ScrollPhase=ScrollPhase.Update,public val trackpad:Boolean=false,public val modifiers:Modifiers=Modifiers()):InputEvent
 public data class Text(override val device:DeviceId,public val text:String):InputEvent
 public data class Preedit(override val device:DeviceId,public val text:String?,public val caret:Int=0):InputEvent
 public data class Button(override val device:DeviceId,public val button:GamepadButton,public val down:Boolean):InputEvent
 public data class Axis(override val device:DeviceId,public val axis:GamepadAxis,public val value:Float):InputEvent
 public data class JoystickButton(override val device:DeviceId,public val index:Int,public val down:Boolean):InputEvent
 public data class JoystickAxis(override val device:DeviceId,public val index:Int,public val value:Float):InputEvent
 public data class Connected(public val info:InputDevice):InputEvent {override val device:DeviceId get()=info.id}
 public data class Disconnected(override val device:DeviceId):InputEvent
 public data class Focus(public val focused:Boolean):InputEvent {override val device:DeviceId=DeviceId(0)}
}
public fun InputEvent.Scroll.pixels(lineHeight:Float,pageWidth:Float,pageHeight:Float):Pair<Float,Float> = when(unit){ScrollUnit.Pixel->dx to dy;ScrollUnit.Line->dx*lineHeight to dy*lineHeight;ScrollUnit.Page->dx*pageWidth to dy*pageHeight}
/** An owner-thread dispatcher. State changes precede callbacks; focus/device loss releases held input. */
public class InputDispatcher:AutoCloseable {
 private data class Listener(val id:Long,val priority:Int,val action:(InputEvent)->Boolean)
 private val listeners=mutableListOf<Listener>();private var next=0L;private var closed=false
 private val devices=linkedMapOf<DeviceId,InputDevice>()
 private val keys=linkedMapOf<Pair<DeviceId,Key>,InputEvent.Keyboard>()
 private data class Contact(val device:DeviceId,val id:Long,val button:PointerButton)
 private val pointers=linkedMapOf<Contact,InputEvent.Pointer>()
 private val buttons=linkedMapOf<Pair<DeviceId,GamepadButton>,InputEvent.Button>()
 private val axes=linkedMapOf<Pair<DeviceId,GamepadAxis>,InputEvent.Axis>()
 private val joystickButtons=linkedMapOf<Pair<DeviceId,Int>,InputEvent.JoystickButton>()
 private val joystickAxes=linkedMapOf<Pair<DeviceId,Int>,InputEvent.JoystickAxis>()
 public var mode:InputMode=InputMode.Touch;private set
 public val connectedDevices:List<InputDevice> get()=devices.values.toList()
 public fun pressedKeys(device:DeviceId):Set<Key> = keys.keys.filter{it.first==device}.map{it.second}.toSet()
 public fun listen(priority:Int=0,action:(InputEvent)->Boolean):AutoCloseable {check(!closed);val entry=Listener(++next,priority,action);listeners+=entry;return AutoCloseable{listeners.remove(entry)}}
 public fun dispatch(event:InputEvent):Boolean {
  check(!closed)
  var value=event
  when(event){
   is InputEvent.Keyboard->{val key=event.device to event.key;if(event.action==KeyAction.Up)keys.remove(key)else{if(key in keys)value=event.copy(action=KeyAction.Repeat);keys[key]=value as InputEvent.Keyboard;mode=InputMode.Keyboard}}
   is InputEvent.Pointer->{
    if(!event.x.isFinite() || !event.y.isFinite() || !event.pressure.isFinite())return false
    val key=Contact(event.device,event.id,event.button)
    when(event.action){
     PointerAction.Down->pointers[key]=event
     PointerAction.Up->pointers.remove(key)
     PointerAction.Cancel->pointers.keys.removeAll{it.device==event.device && it.id==event.id}
     PointerAction.Move->pointers.entries.filter{it.key.device==event.device && it.key.id==event.id}.forEach{it.setValue(it.value.copy(x=event.x,y=event.y,pressure=event.pressure))}
     else->Unit
    }
    mode=if(event.kind==PointerKind.Touch)InputMode.Touch else InputMode.Pointer
   }
   is InputEvent.Scroll->{if(!listOf(event.x,event.y,event.dx,event.dy).all{it.isFinite()})return false;mode=InputMode.Pointer}
   is InputEvent.Button->{val key=event.device to event.button;if(event.down){if(buttons.put(key,event)!=null)return true;mode=InputMode.Gamepad}else buttons.remove(key)}
   is InputEvent.Axis->{if(!event.value.isFinite())return false;value=event.copy(value=event.value.coerceIn(-1f,1f));axes[event.device to event.axis]=value as InputEvent.Axis;if(kotlin.math.abs(value.value)>.2f)mode=InputMode.Gamepad}
   is InputEvent.JoystickButton->{if(event.index<0)return false;val key=event.device to event.index;if(event.down){if(joystickButtons.put(key,event)!=null)return true;mode=InputMode.Gamepad}else joystickButtons.remove(key)}
   is InputEvent.JoystickAxis->{if(event.index<0 || !event.value.isFinite())return false;value=event.copy(value=event.value.coerceIn(-1f,1f));joystickAxes[event.device to event.index]=value as InputEvent.JoystickAxis;if(kotlin.math.abs(value.value)>.2f)mode=InputMode.Gamepad}
   is InputEvent.Connected->devices[event.device]=event.info
   is InputEvent.Disconnected->{release(event.device);devices.remove(event.device)}
   is InputEvent.Focus->if(!event.focused)release(null)
   is InputEvent.Preedit->if(event.caret<0 || event.caret>(event.text?.length ?: 0))return false
   is InputEvent.Text->Unit
  }
  return emit(value)
 }
 private fun emit(event:InputEvent):Boolean {for(entry in listeners.sortedWith(compareByDescending<Listener>{it.priority}.thenByDescending{it.id}))if(entry in listeners && entry.action(event))return true;return false}
 private fun release(device:DeviceId?){
  val events=ArrayList<InputEvent>()
  keys.entries.filter{device==null || it.key.first==device}.forEach{events+=it.value.copy(action=KeyAction.Up,modifiers=Modifiers())};keys.keys.removeAll{device==null || it.first==device}
  pointers.entries.filter{device==null || it.key.device==device}.forEach{events+=it.value.copy(action=PointerAction.Cancel)};pointers.keys.removeAll{device==null || it.device==device}
  buttons.entries.filter{device==null || it.key.first==device}.forEach{events+=it.value.copy(down=false)};buttons.keys.removeAll{device==null || it.first==device}
  axes.entries.filter{device==null || it.key.first==device}.forEach{events+=it.value.copy(value=0f)};axes.keys.removeAll{device==null || it.first==device}
  joystickButtons.entries.filter{device==null || it.key.first==device}.forEach{events+=it.value.copy(down=false)};joystickButtons.keys.removeAll{device==null || it.first==device}
  joystickAxes.entries.filter{device==null || it.key.first==device}.forEach{events+=it.value.copy(value=0f)};joystickAxes.keys.removeAll{device==null || it.first==device}
  events.forEach(::emit)
 }
 override fun close(){if(closed)return;release(null);closed=true;listeners.clear();devices.clear()}
}
