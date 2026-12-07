@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.input.browser

import com.mcal.input.*
import kotlin.js.*

private var nextBrowserOwner = 0L
private external interface BrowserEvent : JsAny {
    val kind: Int; val device: Int; val action: Int; val code: Int
    val id: Double; val x: Double; val y: Double; val a: Double; val b: Double
    val flags: Int; val text: String; val name: String; val nativeEditing: Boolean; val standard: Boolean; val precise: Boolean
}
private external interface BrowserBinding : JsAny {
    fun poll(); fun focus(focused: Boolean); fun close()
}

/** One DOM input owner per window. Coordinates are CSS pixels, matching the UI's logical viewport. */
public class BrowserInput private constructor(
    private val dispatcher: InputDispatcher, rootId: String,
    private val onFailure: (Throwable) -> Unit,
) : AutoCloseable {
    private val base = (++nextBrowserOwner) * 1000
    private val devices = mutableSetOf<DeviceId>()
    private var closed = false
    private val binding = browserBinding(rootId) { value ->
        if (closed) false else try { dispatch(value) } catch (error: Throwable) { onFailure(error); false }
    }
    private fun dispatch(value: BrowserEvent): Boolean {
        val device = DeviceId(base + value.device)
        val modifiers = Modifiers(value.flags and 1 != 0, value.flags and 2 != 0,
            value.flags and 4 != 0, value.flags and 8 != 0)
        val event = when (value.kind) {
            0 -> InputEvent.Keyboard(device, KeyMaps.browserCode(value.text), KeyAction.entries[value.action],
                modifiers, textInputOwnsEditing = value.nativeEditing)
            1 -> InputEvent.Pointer(device, value.id.toLong(), PointerKind.entries[value.code],
                PointerAction.entries[value.action], value.x.toFloat(), value.y.toFloat(),
                PointerButton.entries.getOrElse(value.flags ushr 8) { PointerButton.Primary }, value.a.toFloat(), modifiers)
            2 -> InputEvent.Scroll(device, value.x.toFloat(), value.y.toFloat(), value.a.toFloat(), value.b.toFloat(),
                ScrollUnit.entries.getOrElse(value.code) { ScrollUnit.Pixel }, ScrollPhase.entries[value.action],
                value.precise, modifiers)
            3 -> InputEvent.Text(device, value.text)
            4 -> {
                val mapped = if (value.standard) standardButton(value.code) else null
                if (mapped != null) InputEvent.Button(device, mapped, value.action != 0)
                else if (value.standard && value.code in 6..7) return false
                else InputEvent.JoystickButton(device, value.code, value.action != 0)
            }
            5 -> if (value.standard && value.code < 6) InputEvent.Axis(device, GamepadAxis.entries[value.code], value.a.toFloat())
                else InputEvent.JoystickAxis(device, value.code, value.a.toFloat())
            6 -> { devices += device; InputEvent.Connected(InputDevice(device, value.name, DeviceKind.entries[value.code])) }
            7 -> { devices -= device; InputEvent.Disconnected(device) }
            else -> return false
        }
        return dispatcher.dispatch(event)
    }
    public fun pollGamepads() { if (!closed) binding.poll() }
    public fun focus(focused: Boolean) {
        if (closed) return
        binding.focus(focused)
        dispatcher.dispatch(InputEvent.Focus(focused))
    }
    override fun close() {
        if (closed) return
        closed = true
        var failure: Throwable? = null
        fun release(action: () -> Unit) { try { action() } catch (error: Throwable) {
            if (failure == null) failure = error else if (failure !== error) failure?.addSuppressed(error)
        } }
        release { binding.focus(false) }
        release { dispatcher.dispatch(InputEvent.Focus(false)) }
        release { binding.close() }
        devices.toList().forEach { device -> release { dispatcher.dispatch(InputEvent.Disconnected(device)) } }
        devices.clear()
        failure?.let { throw it }
    }
    public companion object {
        public fun bind(rootId: String, dispatcher: InputDispatcher, onFailure: (Throwable) -> Unit = { throw it }): BrowserInput =
            BrowserInput(dispatcher, rootId, onFailure)
    }
}
private fun standardButton(index: Int): GamepadButton? = when (index) {
    0 -> GamepadButton.A; 1 -> GamepadButton.B; 2 -> GamepadButton.X; 3 -> GamepadButton.Y
    4 -> GamepadButton.LeftShoulder; 5 -> GamepadButton.RightShoulder
    8 -> GamepadButton.Back; 9 -> GamepadButton.Start; 10 -> GamepadButton.LeftStick; 11 -> GamepadButton.RightStick
    12 -> GamepadButton.DpadUp; 13 -> GamepadButton.DpadDown; 14 -> GamepadButton.DpadLeft; 15 -> GamepadButton.DpadRight
    16 -> GamepadButton.Guide; 17 -> GamepadButton.Touchpad; else -> null
}

private fun browserBinding(rootId: String, callback: (BrowserEvent) -> Boolean): BrowserBinding = js("""{
    const root=document.getElementById(rootId);
    if(!root)throw new Error('Input root was not found');
    const listeners=[], contacts=new Map(), devices=new Set(), pads=new Map();
    let closed=false, focused=true, wheelTimer=0, scrolling=false, lastWheel=null;
    const emit=value=>!closed && callback(Object.assign({kind:0,device:0,action:0,code:0,id:0,x:0,y:0,a:0,b:0,
        flags:0,text:'',name:'',nativeEditing:false,standard:false,precise:false},value));
    const flags=e=>(e.shiftKey?1:0)|(e.ctrlKey?2:0)|(e.altKey?4:0)|(e.metaKey?8:0);
    const listen=(target,type,action,options)=>{target.addEventListener(type,action,options);listeners.push(()=>target.removeEventListener(type,action,options));};
    function connect(device,code,name){if(!devices.has(device)){devices.add(device);emit({kind:6,device,code,name});}}
    connect(1,0,'Browser keyboard');
    function position(e){const r=root.getBoundingClientRect();return {x:(e.clientX-r.left)*root.clientWidth/(r.width||1),y:(e.clientY-r.top)*root.clientHeight/(r.height||1)};}
    function pointer(e,action){
        if(e.target.closest?.('[data-nativekit-editor]'))return;
        const code=e.pointerType==='touch'?2:e.pointerType==='pen'?3:0,device=code===2?3:code===3?4:2;
        connect(device,code===2?3:code===3?4:1,'Browser '+(e.pointerType||'pointer'));
        const previous=contacts.get(e.pointerId)||0;
        const next=action===2||action===3?0:e.buttons&31;
        const point=position(e);let handled=false;
        const send=(phase,button)=>{handled=emit({kind:1,device,code,action:phase,id:e.pointerId,
            ...point,a:e.pressure||0,flags:flags(e)|(button<<8)})||handled;};
        if(action===0){try{root.setPointerCapture(e.pointerId);}catch(_){}
            if(!root.contains(document.activeElement)||!document.activeElement?.hasAttribute('data-nativekit-editor'))root.querySelector('canvas')?.focus({preventScroll:true});}
        if(action===3){contacts.delete(e.pointerId);send(3,0);}
        else if(action===0||action===1||action===2){
            // Browsers report a mouse chord's extra presses/releases as pointermove, not pointerdown/up.
            if(next)contacts.set(e.pointerId,next);else contacts.delete(e.pointerId);
            for(const [mask,button] of [[1,0],[2,1],[4,2],[8,3],[16,4]]){
                if((previous&mask)&&!(next&mask))send(2,button);
                else if(!(previous&mask)&&(next&mask))send(0,button);
            }
            if(action===1)send(next?1:4,0);
        }else send(action,0);
        if(!next&&(previous||action===3)){try{root.releasePointerCapture(e.pointerId);}catch(_){}}
        if(handled && e.cancelable)e.preventDefault();
    }
    listen(root,'pointerdown',e=>pointer(e,0),{passive:false});
    listen(root,'pointermove',e=>pointer(e,1),{passive:false});
    listen(root,'pointerup',e=>pointer(e,2),{passive:false});
    listen(root,'pointercancel',e=>pointer(e,3));
    listen(root,'pointerleave',e=>{if(!contacts.has(e.pointerId))pointer(e,5);});
    listen(root,'lostpointercapture',e=>{if(contacts.delete(e.pointerId))pointer(e,3);});
    function endWheel(){clearTimeout(wheelTimer);wheelTimer=0;if(scrolling&&lastWheel)emit({...lastWheel,action:2,a:0,b:0});scrolling=false;}
    listen(root,'wheel',e=>{
        lastWheel={kind:2,device:2,code:e.deltaMode,action:scrolling?1:0,...position(e),a:e.deltaX,b:e.deltaY,
            flags:flags(e),precise:e.deltaMode===0};
        connect(2,1,'Browser pointer');const handled=emit(lastWheel);scrolling=true;clearTimeout(wheelTimer);wheelTimer=setTimeout(endWheel,140);
        if(handled&&e.cancelable)e.preventDefault();
    },{passive:false});
    function keyboard(e,up){
        if(!focused)return;
        const nativeEditing=!!e.target.closest?.('[data-nativekit-editor]');
        const handled=emit({kind:0,device:1,action:up?1:e.repeat?2:0,text:e.code,flags:flags(e),nativeEditing});
        if(handled&&e.cancelable)e.preventDefault();
        if(!up&&!handled&&!nativeEditing&&!e.ctrlKey&&!e.metaKey&&!e.altKey&&!e.isComposing&&[...e.key].length===1){
            if(emit({kind:3,device:1,text:e.key})&&e.cancelable)e.preventDefault();
        }
    }
    listen(root,'keydown',e=>keyboard(e,false));listen(root,'keyup',e=>keyboard(e,true));
    listen(root,'contextmenu',e=>{if(!e.target.closest?.('[data-nativekit-editor]'))e.preventDefault();});
    function poll(){
        if(closed||!focused)return;
        let current;try{current=navigator.getGamepads?.()||[];}catch(_){current=[];}
        const present=new Set();
        for(const pad of current){
            if(!pad?.connected||pad.index<0||pad.index>899)continue;
            const device=100+pad.index,standard=pad.mapping==='standard';present.add(device);
            let previous=pads.get(device);
            if(previous?.id!==pad.id){if(previous)emit({kind:7,device});previous={id:pad.id,buttons:[],axes:[],triggers:[]};pads.set(device,previous);
                emit({kind:6,device,code:standard?5:6,name:pad.id||'Browser controller'});}
            for(let i=0;i<pad.buttons.length;i++){
                const button=pad.buttons[i],down=!!button.pressed;
                if(!!previous.buttons[i]!==down)emit({kind:4,device,code:i,action:down?1:0,standard:standard});previous.buttons[i]=down;
                if(standard&&(i===6||i===7)){const a=Number.isFinite(button.value)?button.value:0;
                    if(previous.triggers[i-6]!==a)emit({kind:5,device,code:i===6?4:5,a,standard:true});previous.triggers[i-6]=a;}
            }
            for(let i=0;i<pad.axes.length;i++){const a=Number.isFinite(pad.axes[i])?pad.axes[i]:0;
                if(previous.axes[i]!==a)emit({kind:5,device,code:i,a,standard:standard&&i<4});previous.axes[i]=a;}
        }
        for(const device of pads.keys())if(!present.has(device)){pads.delete(device);emit({kind:7,device});}
    }
    return {poll,focus(value){focused=value;if(!value){endWheel();for(const id of contacts.keys()){try{root.releasePointerCapture(id);}catch(_){}}contacts.clear();
            for(const state of pads.values()){state.buttons=[];state.axes=[];state.triggers=[];}}},
        close(){if(closed)return;endWheel();closed=true;listeners.forEach(remove=>remove());for(const id of contacts.keys()){try{root.releasePointerCapture(id);}catch(_){}}contacts.clear();pads.clear();}};
}""")
