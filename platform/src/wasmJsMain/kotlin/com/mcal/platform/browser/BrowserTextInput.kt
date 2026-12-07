@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.platform.browser

import com.mcal.ui.geometry.UiRect
import com.mcal.ui.input.*
import com.mcal.ui.text.TextRange
import kotlin.js.*

internal class BrowserTextInput(rootId: String, private val changed: () -> Unit) : UiTextInput {
    private var edit: ((UiTextEdit) -> Unit)? = null
    private var submit: (() -> Unit)? = null
    private val bridge = textBinding(rootId, { text, anchor, caret, epoch, sequence, from, to ->
        edit?.invoke(UiTextEdit(text, TextRange(anchor, caret), epoch.toLong(), sequence.toLong(),
            if (from >= 0 && to > from) TextRange(from, to) else null)); changed()
    }, { submit?.invoke(); changed() })
    override fun open(key: String, text: String, bounds: UiRect) = open(key, text, bounds, false, false, false)
    override fun open(key: String, text: String, bounds: UiRect, sensitive: Boolean, singleLine: Boolean, readOnly: Boolean) {
        bridge.open(key, bounds.x.toDouble(), bounds.y.toDouble(), bounds.width.toDouble(), bounds.height.toDouble(), sensitive, singleLine, readOnly)
    }
    override fun updateEditingState(key: String, state: UiTextEditingState, onSubmit: () -> Unit, onEdit: (UiTextEdit) -> Unit) {
        edit = onEdit; submit = onSubmit
        bridge.update(key, state.text, state.selection.start, state.selection.end,
            state.epoch.toString(), state.acknowledgedEdit.toString(), state.composition?.min ?: -1, state.composition?.max ?: -1)
    }
    override fun requestKeyboard() = bridge.focus()
    override fun supportsTouchSelection(): Boolean = true
    override fun clipboard(): String? = bridge.clipboard()
    override fun canPaste(): Boolean = bridge.canPaste()
    override fun paste(onText: (String) -> Unit): Boolean = bridge.paste { value -> onText(value); changed() }
    override fun copyText(text: String, onComplete: (Boolean) -> Unit) = bridge.copy(text) { success -> onComplete(success); changed() }
    override fun setClipboard(text: String) { bridge.copy(text) {} }
    override fun actionLabel(action: UiTextAction): String = when (action) {
        UiTextAction.SelectAll -> "Select all"; UiTextAction.Copy -> "Copy"; UiTextAction.Cut -> "Cut"; UiTextAction.Paste -> "Paste"
    }
    override fun close() { edit = null; submit = null; bridge.clear() }
    fun dispose() { close(); bridge.close() }
}

private external interface TextBinding : JsAny {
    fun open(key: String, x: Double, y: Double, width: Double, height: Double, sensitive: Boolean, singleLine: Boolean, readOnly: Boolean)
    fun update(key: String, text: String, anchor: Int, caret: Int, epoch: String, acknowledged: String, from: Int, to: Int)
    fun focus(); fun clipboard(): String?; fun canPaste(): Boolean
    fun paste(callback: (String) -> Unit): Boolean; fun copy(text: String, callback: (Boolean) -> Unit)
    fun clear(); fun close()
}
private fun textBinding(rootId: String, edit: (String, Int, Int, String, String, Int, Int) -> Unit, submit: () -> Unit): TextBinding = js("""{
    const root=document.getElementById(rootId),area=document.createElement('textarea'),listeners=[];
    if(!root)throw new Error('Text input root was not found');
    area.setAttribute('data-nativekit-editor','');area.autocomplete='off';area.autocapitalize='off';area.spellcheck=false;
    area.style.cssText='position:absolute;opacity:0;pointer-events:none;resize:none;font-size:16px;padding:0;border:0;outline:none;';
    area.tabIndex=-1;root.appendChild(area);
    let key=null,epoch='0',sequence=0n,composing=false,compositionStart=-1,compositionEnd=-1;
    let sensitive=false,singleLine=false,closed=false,mutating=false,localClipboard=null,last=null;
    const listen=(target,type,fn)=>{target.addEventListener(type,fn);listeners.push(()=>target.removeEventListener(type,fn));};
    function publish(){
        if(closed||key===null||mutating)return;
        let a=area.selectionStart||0,c=area.selectionEnd||0;if(area.selectionDirection==='backward')[a,c]=[c,a];
        const value=[area.value,a,c,compositionStart,compositionEnd];if(last&&value.every((v,i)=>v===last[i]))return;
        last=value;sequence++;edit(area.value,a,c,epoch,sequence.toString(),compositionStart,compositionEnd);
    }
    listen(area,'compositionstart',()=>{if(!area.readOnly){composing=true;compositionStart=area.selectionStart;compositionEnd=area.selectionEnd;}});
    listen(area,'input',e=>{if(composing||e.isComposing){if(compositionStart<0)compositionStart=area.selectionStart;
            compositionEnd=area.selectionEnd;}else{compositionStart=compositionEnd=-1;}publish();});
    listen(area,'compositionend',()=>{composing=false;compositionStart=compositionEnd=-1;publish();});
    listen(area,'select',publish);listen(document,'selectionchange',()=>{if(document.activeElement===area)publish();});
    listen(area,'keydown',e=>{if(e.key==='Enter'&&singleLine&&!e.isComposing&&!area.readOnly){e.preventDefault();submit();}});
    listen(area,'copy',e=>{if(sensitive){e.preventDefault();return;}const text=area.value.slice(area.selectionStart,area.selectionEnd);
        if(text){localClipboard=text;if(e.clipboardData){e.clipboardData.setData('text/plain',text);e.preventDefault();}}});
    listen(area,'cut',e=>{if(sensitive||area.readOnly){e.preventDefault();return;}const text=area.value.slice(area.selectionStart,area.selectionEnd);
        if(text&&e.clipboardData){localClipboard=text;e.clipboardData.setData('text/plain',text);e.preventDefault();area.setRangeText('',area.selectionStart,area.selectionEnd,'end');publish();}});
    listen(area,'paste',e=>{if(area.readOnly)return;if(e.clipboardData){const text=e.clipboardData.getData('text/plain');localClipboard=text;e.preventDefault();
        area.setRangeText(singleLine?text.replace(/[\r\n]/g,''):text,area.selectionStart,area.selectionEnd,'end');compositionStart=compositionEnd=-1;publish();}});
    function clear(){const focused=document.activeElement===area;key=null;last=null;epoch='0';sequence=0n;composing=false;compositionStart=compositionEnd=-1;area.value='';area.blur();
        if(focused)root.querySelector('canvas')?.focus({preventScroll:true});}
    return {
        open(next,x,y,width,height,secret,line,readOnly){if(closed)return;if(key!==next){clear();key=next;}
            sensitive=secret;singleLine=line;area.readOnly=readOnly;area.inputMode=readOnly?'none':'text';
            area.style.webkitTextSecurity=secret?'disc':'none';area.style.left=x+'px';area.style.top=y+'px';area.style.width=Math.max(1,width)+'px';area.style.height=Math.max(1,height)+'px';},
        update(next,text,a,c,nextEpoch,ack,from,to){if(closed||key!==next)return;
            if(epoch===nextEpoch&&BigInt(ack)<sequence)return;
            const reset=epoch!==nextEpoch;epoch=nextEpoch;if(reset)sequence=BigInt(ack);else if(BigInt(ack)>sequence)sequence=BigInt(ack);
            mutating=true;try{if(area.value!==text)area.value=text;
                const start=Math.min(a,c),end=Math.max(a,c),direction=a>c?'backward':'forward';
                if(area.selectionStart!==start||area.selectionEnd!==end||area.selectionDirection!==direction)area.setSelectionRange(start,end,direction);
                compositionStart=from;compositionEnd=to;composing=from>=0&&to>from;
                last=[area.value,a,c,from,to];
            }finally{mutating=false;}},
        focus(){if(!closed&&key!==null)area.focus({preventScroll:true});},
        clipboard(){return localClipboard;},canPaste(){return !!navigator.clipboard?.readText||!!localClipboard;},
        paste(callback){if(closed||key===null)return false;const session=epoch,field=key;
            if(navigator.clipboard?.readText){navigator.clipboard.readText().then(text=>{if(!closed&&field===key&&session===epoch){localClipboard=text;callback(text);}},()=>{});return true;}
            if(localClipboard!==null){callback(localClipboard);return true;}return false;},
        copy(text,callback){if(closed){callback(false);return;}const session=epoch,field=key;
            const finish=success=>{if(!closed&&field===key&&session===epoch){if(success)localClipboard=text;callback(success);}};
            if(navigator.clipboard?.writeText){navigator.clipboard.writeText(text).then(()=>finish(true),()=>finish(false));}
            else{
                const previous=document.activeElement,selection=document.getSelection();
                const ranges=selection?Array.from({length:selection.rangeCount},(_,i)=>selection.getRangeAt(i).cloneRange()):[];
                const start=previous?.selectionStart,end=previous?.selectionEnd,direction=previous?.selectionDirection;
                const temporary=document.createElement('textarea');temporary.value=text;temporary.readOnly=true;
                temporary.setAttribute('data-nativekit-editor','');temporary.setAttribute('data-nativekit-clipboard','');
                temporary.style.cssText='position:fixed;left:0;top:0;opacity:0;pointer-events:none;font-size:16px;';
                let success=false;mutating=true;
                try{root.appendChild(temporary);temporary.focus({preventScroll:true});temporary.select();success=document.execCommand('copy');}
                catch(_){}
                finally{temporary.remove();
                    if(!closed&&previous?.isConnected){previous.focus({preventScroll:true});
                        if(typeof start==='number'&&typeof end==='number'&&previous.setSelectionRange)previous.setSelectionRange(start,end,direction);}
                    if(selection&&typeof start!=='number'){selection.removeAllRanges();for(const range of ranges)if(range.commonAncestorContainer.isConnected)selection.addRange(range);}
                    mutating=false;}
                finish(success);}},
        clear,close(){if(closed)return;clear();closed=true;localClipboard=null;listeners.forEach(remove=>remove());area.remove();}
    };
}""")
