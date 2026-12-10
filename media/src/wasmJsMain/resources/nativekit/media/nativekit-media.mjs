const TIMEOUT=30000,MAX_MODULE_BYTES=8*1024*1024;
function reply(kind='',message='',value={}){
    return {kind,message,handle:value.handle??0,info:value.info??'',pcm:value.pcm??new Float32Array(0),frames:value.frames??0,
        firstFrame:value.firstFrame??'0',nanos:value.nanos??'0',end:value.end??false,actual:value.actual??'0',rgba:value.rgba??new Uint8Array(0),duration:value.duration??'0'};
}
async function compile(url){
    const controller=new AbortController(),timer=setTimeout(()=>controller.abort(),TIMEOUT);
    try {const response=await fetch(url,{signal:controller.signal,credentials:'same-origin'});if(!response.ok||!response.body)throw new Error('Cannot load media driver: '+response.status);
        const reader=response.body.getReader(),blocks=[];let size=0;
        try {while(true){const block=await reader.read();if(block.done)break;size+=block.value.length;if(size>MAX_MODULE_BYTES)throw new Error('Media driver exceeds module byte limit');blocks.push(block.value);}}
        finally {await reader.cancel().catch(()=>{});reader.releaseLock();}
        const bytes=new Uint8Array(size);let offset=0;for(const block of blocks){bytes.set(block,offset);offset+=block.length;}
        const module=await WebAssembly.compile(bytes);if(controller.signal.aborted)throw new Error('Media driver loading timed out');return module;
    }finally{clearTimeout(timer);}
}
export async function openMediaFactory(wasmUrl=null,workerUrl=null){
    const module=await compile(wasmUrl??new URL('./nativekit-media.wasm',import.meta.url));
    const worker=new Worker(workerUrl??new URL('./nativekit-media-worker.mjs',import.meta.url),{type:'module',name:'NativeKit Media'});
    const pending=new Map(),sources=new Map(),owners=new Map(),stopped=new Set();let next=1,nextSource=1,terminated=false,closing=null;
    function settle(id,value){const request=pending.get(id);if(request){clearTimeout(request.timer);pending.delete(id);request.resolve(value);}}
    function terminate(message){if(terminated)return;terminated=true;worker.terminate();sources.clear();owners.clear();stopped.clear();for(const id of [...pending.keys()])settle(id,reply('Closed',message));}
    function call(op,args={},teardown=false){
        if(terminated||(closing&&!teardown))return Promise.resolve(reply('Closed','Media worker is closed'));
        if(pending.size>=128||next>0x7fffffff)return Promise.resolve(reply('Limit','Media request limit exceeded'));
        return new Promise(resolve=>{const id=next++,timer=setTimeout(()=>terminate('Media worker operation timed out'),TIMEOUT);pending.set(id,{resolve,timer});
            try{worker.postMessage({id,op,...args});}catch(error){settle(id,reply('Internal',String(error.message??error)));}});
    }
    worker.onmessage=({data})=>{
        if(terminated)return;
        if(data?.readId){const provider=sources.get(data.sourceId);
            Promise.resolve().then(()=>{
                if(!provider||stopped.has(data.sourceId))throw {kind:'Cancelled',message:'Media source was stopped'};
                if(!Number.isSafeInteger(data.position)||data.position<0||!Number.isInteger(data.length)||data.length<1||data.length>65536)throw new Error('Invalid media source request');
                return provider.read(data.position,data.length);
            }).then(bytes=>{
                if(bytes.byteLength!==data.length)throw {kind:'Decode',message:'Media source was truncated'};
                const buffer=bytes.buffer.slice(bytes.byteOffset,bytes.byteOffset+bytes.byteLength);
                if(!terminated)worker.postMessage({op:'sourceReply',readId:data.readId,ok:true,bytes:buffer},[buffer]);
            }).catch(error=>{if(!terminated)worker.postMessage({op:'sourceReply',readId:data.readId,ok:false,kind:error.kind??'Io',message:String(error.message??error)});});return;
        }
        if(!data||!pending.has(data.id)||typeof data.ok!=='boolean'){terminate('Invalid media worker response');return;}
        try{settle(data.id,data.ok?reply('','',data.result):reply(data.error.kind,data.error.message));}catch{terminate('Invalid media worker payload');}
    };
    worker.onerror=event=>terminate(String(event.message??'Media worker failed'));worker.onmessageerror=()=>terminate('Media worker message could not be decoded');
    const api=Object.freeze({
        openBlob(blob,options){return call('openBlob',{blob,options});},
        openVideoBlob(blob,options,preference,maximum){return call('openBlob',{blob,options,video:true,preference,maximum});},
        async openVideoSource(size,provider,options,preference,maximum){
            if(nextSource>0x7fffffff)return reply('Limit','Media source identifier range exhausted');const sourceId=nextSource++;sources.set(sourceId,provider);
            const result=await call('openSource',{size,sourceId,options,video:true,preference,maximum});if(!result.kind)owners.set(result.handle,sourceId);else sources.delete(sourceId);return result;
        },
        async openSource(size,provider,options){
            if(nextSource>0x7fffffff)return reply('Limit','Media source identifier range exhausted');const sourceId=nextSource++;sources.set(sourceId,provider);
            const result=await call('openSource',{size,sourceId,options});if(!result.kind)owners.set(result.handle,sourceId);else sources.delete(sourceId);return result;
        },
        read(handle,frames){return call('read',{handle,frames});},seek(handle,frame){return call('seek',{handle,frame});},
        readVideo(handle){return call('readVideo',{handle});},seekVideo(handle,nanos){return call('seekVideo',{handle,nanos});},
        stop(handle){const source=owners.get(handle);if(source)stopped.add(source);},
        async closeDecoder(handle){try{return await call('closeDecoder',{handle},true);}finally{const source=owners.get(handle);owners.delete(handle);if(source){sources.delete(source);stopped.delete(source);}}},
        close(){if(!closing)closing=(async()=>{if(terminated)return reply();try{return await call('dispose',{},true);}finally{terminate('Media worker is closed');}})();return closing;},
    });
    try{const result=await call('init',{module});if(result.kind)throw new Error(result.message);return api;}catch(error){await api.close();throw error;}
}
