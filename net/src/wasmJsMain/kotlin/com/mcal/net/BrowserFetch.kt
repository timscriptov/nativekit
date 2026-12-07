@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.net

import kotlin.js.*
import org.khronos.webgl.Int8Array

internal external interface FetchHead : JsAny {
    val status: Int; val url: String; val headers: String; val error: String?; val kind: String?
}
internal external interface FetchChunk : JsAny {
    val bytes: Int8Array?; val done: Boolean; val error: String?; val kind: String?
}
internal external interface FetchExchange : JsAny {
    fun head(): Promise<FetchHead>
    fun read(): Promise<FetchChunk>
    fun close(): Promise<JsAny?>
}
internal fun fetchAvailable(): Boolean = js("typeof globalThis.fetch === 'function' && typeof globalThis.AbortController === 'function'")
internal fun fetchExchange(url: String, method: String, headers: String, payload: JsAny?, rejectRedirects: Boolean,
    headersTimeout: Double, readTimeout: Double, callTimeout: Double): FetchExchange = js("""{
    const controller=new AbortController();
    let reader=null,closed=false,failure=null,cleanup=null,ended=false;
    function timer(duration,expire){
        if(!duration)return ()=>{};
        const started=performance.now();let handle=0,cancelled=false;
        const tick=()=>{if(cancelled)return;const remaining=duration-(performance.now()-started);
            if(remaining<=0){expire();return;}handle=setTimeout(tick,Math.min(remaining,2147483647));};
        tick();return ()=>{cancelled=true;clearTimeout(handle);};
    }
    function fail(kind,message){if(!failure)failure={kind,message};controller.abort();}
    const cancelCall=timer(callTimeout,()=>fail('Timeout','HTTP call deadline exceeded'));
    const cancelHeaders=timer(headersTimeout,()=>fail('Timeout','Response headers deadline exceeded'));
    const badHead=()=>({status:0,url:'',headers:'[]',error:failure.message,kind:failure.kind});
    const badChunk=()=>({bytes:null,done:false,error:failure.message,kind:failure.kind});
    const head=Promise.resolve().then(()=>fetch(url,{
        method,headers:JSON.parse(headers),body:payload===null?undefined:payload,signal:controller.signal,
        credentials:'same-origin',redirect:rejectRedirects?'manual':'follow',cache:'no-store',
    })).then(async response=>{
        cancelHeaders();
        if(closed||failure){await response.body?.cancel().catch(()=>{});return badHead();}
        if(response.type==='opaqueredirect'||rejectRedirects&&[301,302,303,307,308].includes(response.status)){
            fail('Redirect','HTTP redirect was rejected');await response.body?.cancel().catch(()=>{});return badHead();
        }
        if(response.type==='opaque'){
            fail('Unsupported','Browser policy hides this HTTP response');await response.body?.cancel().catch(()=>{});return badHead();
        }
        reader=response.body?.getReader()||null;
        if(!reader){ended=true;cancelCall();}
        return {status:response.status,url:response.url,headers:JSON.stringify([...response.headers]),error:null,kind:null};
    }).catch(error=>{
        cancelHeaders();cancelCall();if(!failure)failure={kind:'Connection',message:String(error.message||'Browser HTTP request failed')};
        return badHead();
    });
    return {
        head:()=>head,
        async read(){
            if(failure)return badChunk();
            if(ended||!reader)return {bytes:null,done:true,error:null,kind:null};
            const cancelRead=timer(readTimeout,()=>fail('Timeout','Response body read deadline exceeded'));
            try{
                const part=await reader.read();
                if(failure)return badChunk();
                if(part.done){ended=true;cancelCall();return {bytes:null,done:true,error:null,kind:null};}
                const bytes=part.value;
                return {bytes:new Int8Array(bytes.buffer,bytes.byteOffset,bytes.byteLength),done:false,error:null,kind:null};
            }catch(error){
                cancelCall();if(!failure)failure={kind:'Transport',message:String(error.message||'Browser response body failed')};
                return badChunk();
            }finally{cancelRead();}
        },
        close(){
            if(cleanup)return cleanup;
            closed=true;fail('Closed','HTTP resource is closed');cancelCall();cancelHeaders();
            cleanup=head.then(async ()=>{
                if(reader){try{await reader.cancel();}catch(_){}try{reader.releaseLock();}catch(_){}reader=null;}
                return null;
            });
            return cleanup;
        },
    };
}""")
