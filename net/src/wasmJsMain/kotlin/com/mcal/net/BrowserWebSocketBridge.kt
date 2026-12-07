@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.net

import kotlin.js.*
import org.khronos.webgl.Int8Array

internal external interface BrowserSocketResult : JsAny {
    val error: String?; val kind: String?; val done: Boolean
    val text: String?; val bytes: Int8Array?; val protocol: String?
}
internal external interface BrowserSocketExchange : JsAny {
    fun open(): Promise<BrowserSocketResult>
    fun read(): Promise<BrowserSocketResult>
    fun send(kind: Int, bytes: Int8Array): Promise<BrowserSocketResult>
    fun close(code: Int, reason: String): Promise<JsAny?>
    fun abort()
    fun state(): Int
    fun closeInfo(): String?
}
internal fun browserWebSocketAvailable(): Boolean = js("typeof globalThis.WebSocket === 'function'")
internal fun browserWebSocketExchange(url: String, protocols: String, maximumBytes: Int, maximumQueue: Int,
    openTimeout: Double, writeTimeout: Double, closeTimeout: Double, changed: () -> Unit): BrowserSocketExchange = js("""{
    let socket=null,phase=0,ended=false,released=false,initialized=false,notify=changed;
    let failure=null,closingInfo=null,queue=[],reader=null,sendPending=null,closePromise=null,closeResolve=null;
    let resolveOpen;
    const opened=new Promise(resolve=>{resolveOpen=resolve;});
    const ok=()=>({error:null,kind:null,done:false,text:null,bytes:null,protocol:socket?.protocol||null});
    const bad=()=>({...ok(),error:failure?.message||'WebSocket resource is closed',kind:failure?.kind||'Closed'});
    const closedRead=()=>({...ok(),error:'WebSocket resource is closed',kind:'Closed'});
    function timer(duration,expire){
        const started=performance.now();let handle=0,cancelled=false;
        const tick=()=>{if(cancelled)return;const remaining=duration-(performance.now()-started);
            if(remaining<=0){expire();return;}handle=setTimeout(tick,Math.min(remaining,2147483647));};
        tick();return ()=>{cancelled=true;clearTimeout(handle);};
    }
    let cancelOpen=()=>{},cancelClose=()=>{};
    function finish(info,error){
        if(ended)return;
        ended=true;if(error&&!failure)failure=error;
        phase=failure?4:3;closingInfo=info;cancelOpen();cancelClose();
        resolveOpen(bad());
        if(reader){reader(failure?bad():{...ok(),done:true});reader=null;}
        if(sendPending){sendPending(bad());sendPending=null;}
        if(socket){socket.onopen=null;socket.onmessage=null;socket.onerror=null;socket.onclose=null;}
        if(initialized)notify?.();notify=null;
        if(closeResolve){closeResolve(null);closeResolve=null;}
    }
    function fail(kind,message){
        if(ended)return;
        try{socket?.close(3000,'SDK transport failure');}catch(_){}
        finish({code:1006,reason:'',wasClean:false},{kind,message});
    }
    try{
        socket=new WebSocket(url,JSON.parse(protocols));socket.binaryType='arraybuffer';
        socket.onopen=()=>{if(ended)return;phase=1;cancelOpen();resolveOpen(ok());notify?.();};
        socket.onmessage=event=>{
            if(ended||released)return;
            const text=typeof event.data==='string'?event.data:null;
            const bytes=text===null?new Int8Array(event.data):null;
            const size=text===null?bytes.byteLength:new TextEncoder().encode(text).byteLength;
            if(size>maximumBytes){fail('Limit','WebSocket message exceeds its byte limit');return;}
            const message={...ok(),text,bytes};
            if(reader){const deliver=reader;reader=null;deliver(message);}
            else if(queue.length<maximumQueue)queue.push(message);
            else fail('Limit','Browser WebSocket receive queue is full');
        };
        socket.onerror=()=>fail(phase===0?'Connection':'Transport','Browser WebSocket failed');
        socket.onclose=event=>finish({code:event.code,reason:event.reason,wasClean:event.wasClean},
            event.wasClean?null:{kind:'Transport',message:'WebSocket closed without a clean handshake'});
        cancelOpen=timer(openTimeout,()=>fail('Timeout','WebSocket open deadline exceeded'));
    }catch(_){fail('InvalidRequest','Browser rejected the WebSocket URL or subprotocols');}
    initialized=true;
    return {
        open:()=>opened,
        state:()=>phase,
        closeInfo:()=>closingInfo===null?null:JSON.stringify(closingInfo),
        read(){
            if(released)return Promise.resolve(closedRead());
            if(queue.length)return Promise.resolve(queue.shift());
            if(failure)return Promise.resolve(bad());
            if(ended)return Promise.resolve({...ok(),done:true});
            return new Promise(resolve=>{reader=resolve;});
        },
        send(kind,bytes){
            if(released||ended||phase!==1)return Promise.resolve(bad());
            if(bytes.byteLength>maximumBytes)return Promise.resolve({...ok(),error:'WebSocket message exceeds its byte limit',kind:'Limit'});
            return new Promise(resolve=>{
                let poll=0,cancelWrite=()=>{},settled=false;
                const settle=result=>{if(settled)return;settled=true;clearTimeout(poll);cancelWrite();sendPending=null;resolve(result);};
                sendPending=settle;
                try{
                    socket.send(kind===1?new TextDecoder('utf-8',{fatal:true}).decode(bytes):bytes);
                    cancelWrite=timer(writeTimeout,()=>fail('Timeout','WebSocket send deadline exceeded'));
                    const check=()=>{if(settled)return;if(ended||phase!==1){settle(bad());return;}
                        if(socket.bufferedAmount===0){settle(ok());return;}poll=setTimeout(check,4);};
                    check();
                }catch(_){fail('Transport','Cannot send browser WebSocket message');}
            });
        },
        close(code,reason){
            if(closePromise)return closePromise;
            released=true;queue=[];
            if(reader){reader(closedRead());reader=null;}
            if(sendPending){sendPending(closedRead());sendPending=null;}
            if(ended){closePromise=Promise.resolve(null);return closePromise;}
            phase=2;notify?.();
            closePromise=new Promise(resolve=>{closeResolve=resolve;});
            cancelClose=timer(closeTimeout,()=>fail('Timeout','WebSocket close deadline exceeded'));
            try{socket.close(code,reason);}catch(_){fail('Transport','Cannot close browser WebSocket');}
            return closePromise;
        },
        abort(){
            released=true;queue=[];
            if(reader){reader(closedRead());reader=null;}
            try{socket?.close();}catch(_){}
            finish({code:1006,reason:'',wasClean:false},null);
        },
    };
}""")
