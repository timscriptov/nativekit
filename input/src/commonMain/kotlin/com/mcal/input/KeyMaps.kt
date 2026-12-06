package com.mcal.input

/** Key translation only. Unicode text/composition is delivered through Text/Preedit events. */
public object KeyMaps {
 public fun sdlScanCode(code:Int):Key=when(code){
  in 4..29->Key.entries[Key.A.ordinal+code-4]
  in 30..38->Key.entries[Key.Digit1.ordinal+code-30]
  39->Key.Digit0;40,88->Key.Enter;41->Key.Escape;42->Key.Backspace;43->Key.Tab;44->Key.Space;57->Key.CapsLock
  in 58..69->Key.entries[Key.F1.ordinal+code-58]
  73->Key.Insert;74->Key.Home;75->Key.PageUp;76->Key.Delete;77->Key.End;78->Key.PageDown;79->Key.Right;80->Key.Left;81->Key.Down;82->Key.Up;83->Key.NumLock
  224,228->Key.Control;225,229->Key.Shift;226,230->Key.Alt;227,231->Key.Meta;else->Key.Unknown
 }
 public fun windowsVirtualKey(code:Int):Key=when(code){
  in 0x41..0x5a->Key.entries[Key.A.ordinal+code-0x41]
  in 0x30..0x39->Key.entries[Key.Digit0.ordinal+code-0x30]
  in 0x70..0x7b->Key.entries[Key.F1.ordinal+code-0x70]
  0x08->Key.Backspace;0x09->Key.Tab;0x0d->Key.Enter;0x10,0xa0,0xa1->Key.Shift;0x11,0xa2,0xa3->Key.Control;0x12,0xa4,0xa5->Key.Alt;0x14->Key.CapsLock;0x1b->Key.Escape;0x20->Key.Space;0x21->Key.PageUp;0x22->Key.PageDown;0x23->Key.End;0x24->Key.Home;0x25->Key.Left;0x26->Key.Up;0x27->Key.Right;0x28->Key.Down;0x2d->Key.Insert;0x2e->Key.Delete;0x5b,0x5c->Key.Meta;0x90->Key.NumLock;else->Key.Unknown
 }
 public fun androidKeyCode(code:Int):Key=when(code){
  in 29..54->Key.entries[Key.A.ordinal+code-29]
  in 7..16->Key.entries[Key.Digit0.ordinal+code-7]
  in 131..142->Key.entries[Key.F1.ordinal+code-131]
  19->Key.Up;20->Key.Down;21->Key.Left;22->Key.Right;23,66,160->Key.Enter;59,60->Key.Shift;57,58->Key.Alt;61->Key.Tab;62->Key.Space;67->Key.Backspace;92->Key.PageUp;93->Key.PageDown;4,111->Key.Escape;112->Key.Delete;113,114->Key.Control;115->Key.CapsLock;116->Key.NumLock;117,118->Key.Meta;122->Key.Home;123->Key.End;124->Key.Insert;else->Key.Unknown
 }
 public fun browserCode(code:String):Key=when {
  code.length==4 && code.startsWith("Key") && code[3] in 'A'..'Z'->Key.entries[Key.A.ordinal+code[3].code-'A'.code]
  code.length==6 && code.startsWith("Digit") && code[5] in '0'..'9'->Key.entries[Key.Digit0.ordinal+code[5].code-'0'.code]
  code.startsWith("F") && code.drop(1).toIntOrNull()?.let{it in 1..12}==true->Key.entries[Key.F1.ordinal+code.drop(1).toInt()-1]
  else->when(code){"ArrowLeft"->Key.Left;"ArrowRight"->Key.Right;"ArrowUp"->Key.Up;"ArrowDown"->Key.Down;"NumpadEnter"->Key.Enter;"ShiftLeft","ShiftRight"->Key.Shift;"ControlLeft","ControlRight"->Key.Control;"AltLeft","AltRight"->Key.Alt;"MetaLeft","MetaRight","OSLeft","OSRight"->Key.Meta;else->Key.entries.firstOrNull{it.name==code} ?: Key.Unknown}
 }
 public fun sdlModifiers(bits:Int):Modifiers=Modifiers(bits and 0x0003!=0,bits and 0x00c0!=0,bits and 0x0300!=0,bits and 0x0c00!=0)
 public fun androidModifiers(bits:Int):Modifiers=Modifiers(bits and 0xc1!=0,bits and 0x7000!=0,bits and 0x32!=0,bits and 0x70000!=0)
 public fun sdlButton(button:Int):GamepadButton?=GamepadButton.entries.getOrNull(button)
 public fun sdlAxis(axis:Int):GamepadAxis?=GamepadAxis.entries.getOrNull(axis)
 public fun signedAxis(value:Int):Float=if(value>=0)(value/32767f).coerceIn(0f,1f)else(value/32768f).coerceIn(-1f,0f)
 public fun sdlPointerButton(button:Int):PointerButton?=when(button){1->PointerButton.Primary;2->PointerButton.Middle;3->PointerButton.Secondary;4->PointerButton.Back;5->PointerButton.Forward;else->null}
}
public data class KeyChord(public val key:Key,public val modifiers:Modifiers=Modifiers())
/** Binding changes affect subsequent events; the dispatcher owns listener ordering and consumption. */
public class ActionBindings {
 private data class Binding(val repeat:Boolean,val action:()->Boolean)
 private val bindings=mutableMapOf<KeyChord,Binding>()
 public fun bind(chord:KeyChord,repeat:Boolean=false,action:()->Boolean):AutoCloseable {val binding=Binding(repeat,action);check(chord !in bindings){"Duplicate key binding"};bindings[chord]=binding;return AutoCloseable{if(bindings[chord]===binding)bindings.remove(chord)}}
 public fun handle(event:InputEvent):Boolean {if(event !is InputEvent.Keyboard || event.action==KeyAction.Up)return false;val binding=bindings[KeyChord(event.key,event.modifiers)] ?: return false;return if(event.action==KeyAction.Repeat && !binding.repeat)true else binding.action()}
}
