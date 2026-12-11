@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.ui.semantics

import com.mcal.ui.text.TextRange
import org.w3c.dom.HTMLElement
import kotlin.js.*

/** A real DOM accessibility tree mirroring canvas nodes, with actions routed back to the scene. */
public class BrowserUiAccessibilityBridge(parent: HTMLElement) : UiAccessibilityBridge {
    private var action: ((UiAccessibilityRequest) -> Boolean)? = null
    private var closed = false
    private val tree = accessibilityTree(parent) { key, name, text, anchor, caret, value ->
        val kind = UiAccessibilityAction.entries.firstOrNull { it.name == name }
        if (closed || kind == null) false else action?.invoke(UiAccessibilityRequest(key, kind, text,
            if (anchor >= 0 && caret >= 0) TextRange(anchor, caret) else null,
            value.toFloat().takeIf { it.isFinite() })) ?: false
    }
    override fun update(nodes: List<UiSemantics>, onAction: (UiAccessibilityRequest) -> Boolean) {
        check(!closed) { "Accessibility bridge is closed" }
        action = onAction
        tree.update(nodes.encodeAccessibilitySnapshot())
    }
    override fun close() { if (closed) return; closed = true; action = null; tree.close() }
}

private external interface AccessibilityTree : JsAny { fun update(snapshot: String); fun close() }
private fun accessibilityTree(parent: HTMLElement, action: (String, String, String?, Int, Int, Double) -> Boolean): AccessibilityTree = js("""{
    const root=document.createElement('div'),nodes=new Map();let closed=false,mutating=false;
    root.setAttribute('data-nativekit-accessibility','');root.style.cssText='position:absolute;inset:0;pointer-events:none;opacity:0;overflow:hidden;';
    parent.appendChild(root);
    const roles={Text:'text',Dialog:'dialog',Button:'button',Tab:'tab',Switch:'switch',Slider:'slider',TextField:'textbox',Checkbox:'checkbox',RadioButton:'radio',Image:'img',ScrollView:'region'};
    function request(key,name,text=null,a=-1,c=-1,value=NaN){if(closed||mutating)return false;return action(key,name,text,a,c,value);}
    function create(node){
        const element=document.createElement(node.role==='TextField'?(node.password?'input':'textarea'):'div');
        if(node.password)element.type='password';element.style.cssText='position:absolute;pointer-events:none;margin:0;padding:0;border:0;';
        element.addEventListener('focus',()=>request(node.key,'Focus'));
        element.addEventListener('click',()=>request(node.key,'Activate'));
        element.addEventListener('keydown',e=>{
            if(e.key==='Enter'||e.key===' '){if(node.role!=='TextField'){e.preventDefault();request(node.key,'Activate');}}
            if(node.role==='Slider'&&(e.key==='ArrowRight'||e.key==='ArrowUp'||e.key==='ArrowLeft'||e.key==='ArrowDown')){
                e.preventDefault();request(node.key,e.key==='ArrowRight'||e.key==='ArrowUp'?'Increment':'Decrement');}
        });
        if(node.role==='TextField'){
            element.addEventListener('input',()=>request(node.key,'SetText',element.value,element.selectionStart||0,element.selectionEnd||0));
            element.addEventListener('select',()=>{
                // setSelectionRange queues select after update's mutating guard has cleared.
                // Publishing another field's model must never act like a user's focus/selection.
                const entry=nodes.get(node.key);
                if(entry?.element!==element)return;
                const start=element.selectionStart||0,end=element.selectionEnd||0;
                const direction=start===end?'none':element.selectionDirection==='backward'?'backward':'forward';
                if(start===entry.start&&end===entry.end&&direction===entry.direction)return;
                request(node.key,'SetSelection',null,direction==='backward'?end:start,direction==='backward'?start:end);
            });
        }
        root.appendChild(element);return {element,role:node.role,password:node.password};
    }
    return {
        update(snapshot){if(closed)return;const next=JSON.parse(snapshot),keep=new Set(),ordered=[];let focusedElement=null;mutating=true;
            try{for(const node of next){keep.add(node.key);let entry=nodes.get(node.key);
                if(entry&&(entry.role!==node.role||entry.password!==node.password)){entry.element.remove();nodes.delete(node.key);entry=null;}
                if(!entry){entry=create(node);nodes.set(node.key,entry);}const element=entry.element;
                element.setAttribute('role',roles[node.role]);element.setAttribute('aria-label',node.label||'');
                element.setAttribute('aria-disabled',String(!node.enabled));element.setAttribute('aria-readonly',String(node.readOnly));
                element.tabIndex=node.enabled&&node.actions.includes('Focus')?0:-1;
                if(node.checked!==undefined)element.setAttribute('aria-checked',String(node.checked));else element.removeAttribute('aria-checked');
                if(node.selected!==undefined)element.setAttribute('aria-selected',String(node.selected));else element.removeAttribute('aria-selected');
                if(node.range){element.setAttribute('aria-valuenow',String(node.range.value));element.setAttribute('aria-valuemin',String(node.range.minimum));element.setAttribute('aria-valuemax',String(node.range.maximum));}
                if(node.role==='TextField'){element.readOnly=node.readOnly;element.disabled=!node.enabled;
                    if(!node.password&&element.value!==(node.value||''))element.value=node.value||'';
                    if(!node.password&&node.anchor!==undefined){
                        entry.start=Math.min(node.anchor,node.caret);entry.end=Math.max(node.anchor,node.caret);
                        entry.direction=entry.start===entry.end?'none':node.anchor>node.caret?'backward':'forward';
                        if(element.selectionStart!==entry.start||element.selectionEnd!==entry.end||element.selectionDirection!==entry.direction)
                            element.setSelectionRange(entry.start,entry.end,entry.direction);
                    }
                }else element.textContent=node.role==='Text'?node.label:(node.value||'');
                element.style.left=node.x+'px';element.style.top=node.y+'px';element.style.width=Math.max(1,node.width)+'px';element.style.height=Math.max(1,node.height)+'px';
                ordered.push(element);if(node.focused)focusedElement=element;
            }for(const [key,entry]of nodes)if(!keep.has(key)){entry.element.remove();nodes.delete(key);}
                // appendChild even in an unchanged order detaches focused controls and loses focus.
                // Only move nodes when their actual order changes, then resolve focus once.
                let cursor=root.firstElementChild;
                for(const element of ordered){if(element!==cursor)root.insertBefore(element,cursor);cursor=element.nextElementSibling;}
                const active=document.activeElement;
                const nativeEditor=active?.hasAttribute('data-nativekit-editor')&&parent.contains(active);
                if(focusedElement&&active!==focusedElement&&!nativeEditor&&!parent.querySelector('[data-nativekit-editor]:focus'))
                    focusedElement.focus({preventScroll:true});
            }
            finally{mutating=false;}
        },
        close(){if(closed)return;closed=true;nodes.clear();root.remove();}
    };
}""")
