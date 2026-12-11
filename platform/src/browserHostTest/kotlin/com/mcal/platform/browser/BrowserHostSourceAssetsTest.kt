@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.platform.browser

import kotlin.js.*
import kotlin.test.*
import kotlinx.coroutines.await
import kotlinx.coroutines.test.runTest

private var hostSourceVerification: Promise<JsString>? = null

/** Also called by host-owner cases so a filtered browser run still verifies its served resources. */
internal suspend fun verifyBrowserHostSourceAssets(): String {
    val pending = hostSourceVerification ?: verifyHostSourceBytes().also { hostSourceVerification = it }
    return pending.await().toString()
}
private fun verifyHostSourceBytes(): Promise<JsString> = js("""(async()=>{
    const proof=globalThis.__karma__?.config?.nativekitHostGate;
    const prefixes={rhi:'nativekit/renderer/0.1.0-alpha.1/',text:'nativekit/text/',image:'nativekit/image/'};
    const fonts=['Inter.ttf','JetBrainsMono-Regular.ttf','NotoSerif.ttf','NotoSansArabic.ttf','NotoSansHebrew.ttf'];
    if(!proof||!Array.isArray(proof.components)||proof.components.length!==3||!proof.fonts||
        Object.keys(proof.fonts).length!==fonts.length||fonts.some(name=>!Object.hasOwn(proof.fonts,name)))throw new Error('Missing current source browser host proof');
    const controller=new AbortController(),timer=setTimeout(()=>controller.abort(),30000);let total=0;
    async function read(path,maximum,expected){
        if(!path||path.includes('\\')||path.split('/').some(part=>!part||part==='.'||part==='..')||!/^[a-f0-9]{64}$/.test(expected||''))throw new Error('Invalid browser host asset proof');
        const response=await fetch(new URL(path,document.baseURI),{cache:'no-store',signal:controller.signal});
        if(!response.ok||!response.body)throw new Error('Cannot fetch current source host asset: '+path);
        const reader=response.body.getReader(),chunks=[];let size=0;
        try{while(true){const block=await reader.read();if(block.done)break;size+=block.value.byteLength;total+=block.value.byteLength;
            if(size>maximum||total>128*1024*1024)throw new Error('Served browser host assets exceed byte budget');chunks.push(block.value);}}
        finally{await reader.cancel().catch(()=>{});reader.releaseLock();}
        const bytes=new Uint8Array(size);let offset=0;for(const chunk of chunks){bytes.set(chunk,offset);offset+=chunk.length;}
        const digest=await crypto.subtle.digest('SHA-256',bytes);
        const hash=Array.from(new Uint8Array(digest),byte=>byte.toString(16).padStart(2,'0')).join('');
        if(hash!==expected)throw new Error('Served browser host bytes differ from the current source JAR: '+path);
        return bytes;
    }
    try{
        const found=new Set();let rendererHash;
        for(const component of proof.components){
            if(!Object.hasOwn(prefixes,component.name)||found.has(component.name)||component.prefix!==prefixes[component.name]||!component.assets||
                Object.keys(component.assets).length>64||!Array.isArray(component.functions)||!component.functions.length||component.functions.length>256)throw new Error('Invalid host component proof');
            found.add(component.name);
            const required=['build.json','Cargo.lock','LICENSE.txt','licenses/dependencies.json',component.wasm];
            required.push(...(component.name==='rhi'?['renderer.js','nativekit-renderer.mjs','nativekit-canvas2d.mjs','runtime.properties']:
                ['exports.txt','nativekit-'+component.name+'.mjs',component.name==='text'?'nativekit-text-engine.mjs':'nativekit-image-worker.mjs']));
            if(required.some(name=>!Object.hasOwn(component.assets,name)))throw new Error('Incomplete browser host component proof');
            const bytes={};for(const [name,hash]of Object.entries(component.assets)){
                const maximum=name.endsWith('.wasm')?(component.name==='rhi'?8:16)*1024*1024:2*1024*1024;
                bytes[name]=await read(component.prefix+name,maximum,hash);
            }
            const manifest=JSON.parse(new TextDecoder('utf-8',{fatal:true}).decode(bytes['build.json']));
            if(manifest.target!=='wasm32-unknown-unknown'||(component.name==='rhi'?
                manifest.schema!==1||manifest.producer!=='current-renderer-rust-source'||manifest.abiContract?.abi!==1||manifest.resourcePath!==component.prefix.slice(0,-1):manifest.abi!==1))throw new Error('Invalid served host source provenance');
            for(const [name,hash]of Object.entries(component.assets))if(name!=='build.json'&&manifest.files?.[name]!==hash)throw new Error('Host served manifest hash mismatch');
            const wasm=await WebAssembly.compile(bytes[component.wasm]);
            const exports=new Map(WebAssembly.Module.exports(wasm).map(value=>[value.name,value.kind]));
            for(const name of component.functions)if(typeof name!=='string'||exports.get(name)!=='function')throw new Error('Current host Wasm function export missing');
            if(exports.get('memory')!=='memory')throw new Error('Current host Wasm memory export missing');
            if(component.name==='rhi'){
                const module=await import(/* webpackIgnore: true */ new URL(component.prefix+'renderer.js',document.baseURI).href);
                await module.default({module_or_path:wasm});
                if(module.browserAbiVersion()!==1||typeof module.WebRenderer?.open!=='function')throw new Error('Current Renderer binding ABI mismatch');
                rendererHash=component.assets[component.wasm];
            }else if(WebAssembly.Module.imports(wasm).length!==0)throw new Error('SDK kernel unexpectedly requires a host adapter');
        }
        for(const name of fonts)await read('fonts/'+name,32*1024*1024,proof.fonts[name]);
        if(found.size!==3||!rendererHash)throw new Error('Incomplete current source host proof');
        return rendererHash;
    }finally{clearTimeout(timer);}
})()""")

class BrowserHostSourceAssetsTest {
    @Test fun freshSourceAssets() = runTest {
        assertTrue(verifyBrowserHostSourceAssets().matches(Regex("[0-9a-f]{64}")))
    }
}
