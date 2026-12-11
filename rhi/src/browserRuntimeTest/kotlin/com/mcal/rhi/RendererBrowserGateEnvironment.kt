@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.rhi

import kotlin.js.*
import kotlinx.coroutines.await

private var rendererGateVerification: Promise<JsString>? = null

/** Verify the bytes actually served to Chrome, including the generated bindings and Wasm ABI. */
internal suspend fun verifyRendererBrowserGateEnvironment(): String {
    val pending = rendererGateVerification ?: verifyRendererBrowserAssets().also { rendererGateVerification = it }
    return pending.await().toString()
}
private fun verifyRendererBrowserAssets(): Promise<JsString> = js("""(async()=>{
    const proof=globalThis.__karma__?.config?.nativekitRendererGate,base='nativekit/renderer/0.1.0-alpha.1/';
    const required=['renderer_bg.wasm','renderer.js','nativekit-renderer.mjs','nativekit-canvas2d.mjs','build.json','Cargo.lock','runtime.properties','licenses/dependencies.json'];
    if(!proof||proof.resourcePath!==base||!proof.assets||!Array.isArray(proof.functions)||proof.functions.length>256||
        Object.keys(proof.assets).length>64||required.some(name=>!Object.hasOwn(proof.assets,name)))throw new Error('Missing fresh Renderer resource proof');
    const controller=new AbortController(),timer=setTimeout(()=>controller.abort(),30000);let total=0;
    async function read(name,expected){
        if(!name||name.includes('\\')||name.split('/').some(part=>!part||part==='.'||part==='..')||!/^[a-f0-9]{64}$/.test(expected||''))throw new Error('Invalid Renderer asset proof');
        const maximum=name.endsWith('.wasm')?8*1024*1024:name==='build.json'||name==='Cargo.lock'?1024*1024:2*1024*1024;
        const response=await fetch(new URL(base+name,document.baseURI),{cache:'no-store',signal:controller.signal});
        if(!response.ok||!response.body)throw new Error('Cannot fetch fresh Renderer asset: '+name);
        const reader=response.body.getReader(),chunks=[];let size=0;
        try{while(true){const block=await reader.read();if(block.done)break;size+=block.value.byteLength;total+=block.value.byteLength;
            if(size>maximum||total>32*1024*1024)throw new Error('Renderer served asset exceeds byte budget');chunks.push(block.value);}}
        finally{await reader.cancel().catch(()=>{});reader.releaseLock();}
        const bytes=new Uint8Array(size);let offset=0;for(const chunk of chunks){bytes.set(chunk,offset);offset+=chunk.length;}
        const digest=await crypto.subtle.digest('SHA-256',bytes);
        const hash=Array.from(new Uint8Array(digest),byte=>byte.toString(16).padStart(2,'0')).join('');
        if(hash!==expected)throw new Error('Served Renderer bytes differ from the current source JAR: '+name);
        return bytes;
    }
    try{
        const assets={};for(const [name,hash]of Object.entries(proof.assets))assets[name]=await read(name,hash);
        const manifest=JSON.parse(new TextDecoder('utf-8',{fatal:true}).decode(assets['build.json']));
        if(manifest.schema!==1||manifest.producer!=='current-renderer-rust-source'||manifest.target!=='wasm32-unknown-unknown'||
            manifest.resourcePath!==base.slice(0,-1)||manifest.abiContract?.abi!==1||manifest.wasmSha256!==proof.assets['renderer_bg.wasm']||
            manifest.bindgenJsSha256!==proof.assets['renderer.js'])throw new Error('Invalid served Renderer source provenance');
        for(const [name,hash]of Object.entries(proof.assets))if(name!=='build.json'&&manifest.files?.[name]!==hash)throw new Error('Renderer served manifest hash mismatch');
        const wasm=await WebAssembly.compile(assets['renderer_bg.wasm']);
        const exports=new Map(WebAssembly.Module.exports(wasm).map(value=>[value.name,value.kind]));
        for(const name of proof.functions)if(typeof name!=='string'||exports.get(name)!=='function')throw new Error('Fresh Renderer Wasm function export missing');
        if(exports.get('memory')!=='memory')throw new Error('Fresh Renderer Wasm memory export missing');
        const module=await import(/* webpackIgnore: true */ new URL(base+'renderer.js',document.baseURI).href);
        await module.default({module_or_path:wasm});
        if(module.browserAbiVersion()!==1||typeof module.WebRenderer?.open!=='function')throw new Error('Fresh Renderer binding ABI mismatch');
        return proof.assets['renderer_bg.wasm'];
    }finally{clearTimeout(timer);}
})()""")
