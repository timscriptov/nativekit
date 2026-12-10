@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.text

import kotlin.js.*
import kotlinx.coroutines.await

private var textGateVerification: Promise<JsString>? = null

/** Check the bytes actually served to Chrome, before any public runtime creates an engine. */
internal suspend fun verifyTextBrowserGateEnvironment(): String {
    val pending = textGateVerification ?: verifyTextBrowserAssets().also { textGateVerification = it }
    return pending.await().toString()
}
private fun verifyTextBrowserAssets(): Promise<JsString> = js("""(async()=>{
    const proof=globalThis.__karma__?.config?.nativekitTextGate;
    if(!proof||!proof.assets||!proof.fonts||!Array.isArray(proof.exports))throw new Error('Missing fresh text resource proof');
    const limits={'nativekit-text.wasm':8*1024*1024,'nativekit-text.mjs':1024*1024,
        'nativekit-text-engine.mjs':1024*1024,'build.json':1024*1024,'Cargo.lock':1024*1024,'exports.txt':65536};
    if(Object.keys(proof.assets).length!==Object.keys(limits).length)throw new Error('Incomplete fresh text asset inventory');
    const controller=new AbortController(),timer=setTimeout(()=>controller.abort(),30000);
    async function read(path,maximum,expected){
        if(!/^[a-f0-9]{64}$/.test(expected||''))throw new Error('Missing expected text asset hash');
        const response=await fetch(new URL(path,document.baseURI),{cache:'no-store',signal:controller.signal});
        if(!response.ok||!response.body)throw new Error('Cannot fetch fresh text gate asset: '+path);
        const reader=response.body.getReader(),chunks=[];let size=0;
        try{while(true){const block=await reader.read();if(block.done)break;size+=block.value.byteLength;
            if(size>maximum)throw new Error('Text gate asset exceeds its byte budget');chunks.push(block.value);}}
        finally{await reader.cancel().catch(()=>{});reader.releaseLock();}
        const bytes=new Uint8Array(size);let offset=0;for(const chunk of chunks){bytes.set(chunk,offset);offset+=chunk.length;}
        const digest=await crypto.subtle.digest('SHA-256',bytes);
        const hash=Array.from(new Uint8Array(digest),byte=>byte.toString(16).padStart(2,'0')).join('');
        if(hash!==expected)throw new Error('Served text gate asset differs from the source JAR: '+path);
        return bytes;
    }
    try{
        const assets={};for(const [name,maximum]of Object.entries(limits))assets[name]=await read('nativekit/text/'+name,maximum,proof.assets[name]);
        for(const name of ['Inter.ttf','NotoSansArabic.ttf'])await read('nativekit/text-test/'+name,32*1024*1024,proof.fonts[name]);
        const manifest=JSON.parse(new TextDecoder('utf-8',{fatal:true}).decode(assets['build.json']));
        if(manifest.abi!==1||manifest.target!=='wasm32-unknown-unknown'||manifest.files['nativekit-text.wasm']!==proof.assets['nativekit-text.wasm'])throw new Error('Invalid served text build provenance');
        const module=await WebAssembly.compile(assets['nativekit-text.wasm']);
        if(WebAssembly.Module.imports(module).length!==0)throw new Error('Text Wasm unexpectedly imports a host adapter');
        const exports=new Map(WebAssembly.Module.exports(module).map(value=>[value.name,value.kind]));
        for(const name of proof.exports)if(exports.get(name)!=='function')throw new Error('Fresh text Wasm export missing: '+name);
        if(exports.get('memory')!=='memory'||!proof.exports.includes('nk_text_layout_options')||!proof.exports.includes('nk_text_attachments'))throw new Error('Fresh text Wasm has no attributed/attachment capability');
        return proof.assets['nativekit-text.wasm'];
    }finally{clearTimeout(timer);}
})()""")
