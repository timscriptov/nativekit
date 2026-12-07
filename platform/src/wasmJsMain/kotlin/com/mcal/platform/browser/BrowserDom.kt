@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.platform.browser

import kotlin.js.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import org.khronos.webgl.*

internal external interface BrowserDom : JsAny {
    val rootId: String; val canvasId: String
    val width: Double; val height: Double; val scale: Double
    val visible: Boolean; val focused: Boolean; val connected: Boolean
    val detached: Boolean; val surfaceLost: Boolean
    val insetLeft: Double; val insetTop: Double; val insetRight: Double; val insetBottom: Double
    fun requestFrame(); fun focusCanvas(); fun replaceCanvas(); fun close()
}
internal fun browserDom(mountId: String?, frame: (Double) -> Unit, changed: () -> Unit): BrowserDom = js("""{
    const mount=mountId===null?document.body:document.getElementById(mountId);
    if(!mount)throw new Error('Application mount was not found');
    const registry=globalThis[Symbol.for('com.mcal.nativekit.windows')]??=new WeakMap();
    if(registry.has(mount))throw new Error('Application mount already has an owner');
    const root=document.createElement('div'), token={};
    root.id='nativekit-window-'+(crypto.randomUUID?.()||Math.random().toString(36).slice(2));
    root.style.cssText=mountId===null?'position:fixed;inset:0;overflow:hidden;touch-action:none;overscroll-behavior:contain;':'position:relative;width:100%;height:100%;overflow:hidden;touch-action:none;overscroll-behavior:contain;';
    const safe=document.createElement('div');safe.style.cssText='position:absolute;visibility:hidden;pointer-events:none;padding:env(safe-area-inset-top) env(safe-area-inset-right) env(safe-area-inset-bottom) env(safe-area-inset-left);';
    let canvas,serial=0,raf=0,closed=false,hidden=false,lost=false;
    const listeners=[];
    function replace(){canvas?.remove();canvas=document.createElement('canvas');canvas.id=root.id+'-canvas-'+(++serial);
        canvas.tabIndex=0;canvas.setAttribute('data-nativekit-canvas','');canvas.setAttribute('aria-label','Application');
        canvas.style.cssText='position:absolute;inset:0;display:block;width:100%;height:100%;outline:none;';
        root.prepend(canvas);lost=false;}
    replace();root.appendChild(safe);mount.appendChild(root);registry.set(mount,token);
    const listen=(target,type,action,options)=>{target.addEventListener(type,action,options);listeners.push(()=>target.removeEventListener(type,action,options));};
    // Mobile browsers shrink the visual viewport for their keyboard without resizing the layout viewport.
    // Keep an SDK-owned full-page window in the visible area; embedded mounts retain their page layout.
    function fitViewport(){if(mountId===null&&window.visualViewport){const view=window.visualViewport;
        root.style.inset='auto';root.style.left=view.offsetLeft+'px';root.style.top=view.offsetTop+'px';
        root.style.width=view.width+'px';root.style.height=view.height+'px';}}
    fitViewport();
    const state=()=>{if(!closed){fitViewport();changed();}};
    const resize=new ResizeObserver(state);resize.observe(root);
    const mutation=new MutationObserver(()=>{if(!root.isConnected)state();});mutation.observe(document,{subtree:true,childList:true});
    listen(window,'resize',state);listen(window,'focus',state);listen(window,'blur',state);
    listen(document,'visibilitychange',state);listen(root,'focusin',state);listen(root,'focusout',()=>queueMicrotask(state));
    listen(window,'pagehide',e=>{hidden=true;if(!e.persisted){root.remove();}state();});
    listen(window,'pageshow',()=>{hidden=false;state();});
    if(window.visualViewport){listen(window.visualViewport,'resize',state);listen(window.visualViewport,'scroll',state);}
    listen(root,'webglcontextlost',()=>{lost=true;state();},true);
    const inset=side=>parseFloat(getComputedStyle(safe)['padding'+side])||0;
    return {get rootId(){return root.id;},get canvasId(){return canvas.id;},
        get width(){return root.clientWidth;},get height(){return root.clientHeight;},
        get scale(){return Number.isFinite(devicePixelRatio)&&devicePixelRatio>0?devicePixelRatio:1;},
        get visible(){return !hidden&&document.visibilityState!=='hidden'&&root.isConnected&&root.clientWidth>0&&root.clientHeight>0;},
        get focused(){return document.hasFocus()&&root.contains(document.activeElement);},
        get connected(){return root.isConnected;},get detached(){return closed||!root.isConnected;},get surfaceLost(){return lost;},
        get insetLeft(){return inset('Left');},get insetTop(){return inset('Top');},get insetRight(){return inset('Right');},get insetBottom(){return inset('Bottom');},
        requestFrame(){if(!closed&&!raf&&!hidden&&document.visibilityState!=='hidden')raf=requestAnimationFrame(time=>{raf=0;if(!closed)frame(time);});},
        focusCanvas(){if(document.activeElement===document.body)canvas.focus({preventScroll:true});},replaceCanvas:replace,
        close(){if(closed)return;closed=true;cancelAnimationFrame(raf);raf=0;resize.disconnect();mutation.disconnect();listeners.forEach(remove=>remove());
            root.remove();if(registry.get(mount)===token)registry.delete(mount);}};
}""")
internal fun deferBrowser(action: () -> Unit): Unit = js("{queueMicrotask(action);}")
internal fun reportBrowser(error: String): Unit = js("{console.error(error);}")
internal fun browserUsesMeta(): Boolean = js("/Mac|iPhone|iPad/.test(navigator.platform)")

internal fun browserStartupReady(): Unit = js("{document.getElementById('nativekit-startup')?.remove();}")
internal fun browserStartupFailed(): Unit = js("""{
    let panel=document.getElementById('nativekit-startup');
    if(!panel){panel=document.createElement('div');panel.id='nativekit-startup';document.body.appendChild(panel);}
    panel.setAttribute('role','alert');panel.replaceChildren();
    const message=document.createElement('p');message.textContent='Could not open the application. Please try again.';
    const retry=document.createElement('button');retry.type='button';retry.textContent='Try again';retry.onclick=()=>location.reload();
    panel.append(message,retry);retry.focus({preventScroll:true});
}""")

private external interface BrowserFetch : JsAny { val promise: Promise<Int8Array>; fun cancel() }
private fun fetchResource(path: String): BrowserFetch = js("""{
    const controller=new AbortController(),timer=setTimeout(()=>controller.abort(),30000);
    const promise=(async()=>{
        const response=await fetch(new URL(path,document.baseURI),{signal:controller.signal,credentials:'same-origin'});
        if(!response.ok||!response.body)throw new Error('Cannot load application resource: '+response.status);
        const reader=response.body.getReader(),chunks=[];let size=0;
        try{while(true){const block=await reader.read();if(block.done)break;size+=block.value.byteLength;
            if(size>32*1024*1024)throw new Error('Application resource exceeds its byte limit');chunks.push(block.value);}}
        finally{await reader.cancel().catch(()=>{});reader.releaseLock();}
        const bytes=new Int8Array(size);let offset=0;for(const chunk of chunks){bytes.set(chunk,offset);offset+=chunk.byteLength;}return bytes;
    })().finally(()=>clearTimeout(timer));
    return {promise,cancel(){controller.abort();}};
}""")
internal suspend fun browserResource(path: String): ByteArray {
    val operation = fetchResource(path)
    try { return operation.promise.await().toByteArray() }
    catch (error: CancellationException) { operation.cancel(); throw error }
}
