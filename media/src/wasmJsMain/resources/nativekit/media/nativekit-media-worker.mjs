import {createMediaEngine,MediaEngineError} from './nativekit-media-engine.mjs';
const handles=new Map(),blobs=new Map(),sources=new Map(),reads=new Map(),cache=new Map();
const CACHE_BYTES=512*1024;let cachedBytes=0,engine=null,nextHandle=1,nextRead=1,disposed=false;
function closed(){return new MediaEngineError('Closed','Media worker is closed');}
function resource(id){const value=handles.get(id);if(!value)throw closed();return value;}
function clearSource(id){blobs.delete(id);sources.delete(id);for(const [key,value]of cache)if(value.owner===id){cachedBytes-=value.bytes.length;cache.delete(key);}}
function readSource(id,position,destination){
    const source=sources.get(id);if(!source)throw closed();
    const count=Math.max(0,Math.min(destination.length,source.size-position));
    async function fill(){let done=0;
        while(done<count){
            const at=position+done;let hit=null;
            for(const [key,value]of cache)if(value.owner===id&&value.start<=at&&at<value.start+value.bytes.length){hit=value;cache.delete(key);cache.set(key,value);break;}
            if(hit){const offset=at-hit.start,n=Math.min(count-done,hit.bytes.length-offset);destination.set(hit.bytes.subarray(offset,offset+n),done);done+=n;continue;}
            // Do not prefetch outside the decoder's request: its per-operation IO
            // budget also covers bytes fetched from a generic SDK source.
            const start=at,length=Math.min(65536,count-done,source.size-start);
            if(nextRead>0x7fffffff)throw new MediaEngineError('Limit','Media source request range exhausted');
            const readId=nextRead++,bytes=await new Promise((resolve,reject)=>{reads.set(readId,{resolve,reject,length});self.postMessage({readId,sourceId:source.main,position:start,length});});
            while(cachedBytes+bytes.length>CACHE_BYTES){const key=cache.keys().next().value;cachedBytes-=cache.get(key).bytes.length;cache.delete(key);}
            cache.set(id+':'+start,{owner:id,start,bytes});cachedBytes+=bytes.length;
        }return count;
    }return fill();
}
async function invoke(message){
    if(message.op==='init'){
        if(engine||disposed)throw closed();let reader=typeof FileReaderSync==='function'?new FileReaderSync():null;
        engine=createMediaEngine(message.module,{read(id,position,destination){
            if(sources.has(id))return readSource(id,position,destination);
            const blob=blobs.get(id);if(!blob)throw closed();
            const part=blob.slice(position,position+destination.length);
            function copy(buffer){const bytes=new Uint8Array(buffer);if(bytes.length>destination.length)throw new MediaEngineError('Io','Invalid media Blob range');destination.set(bytes);return bytes.length;}
            return reader?copy(reader.readAsArrayBuffer(part)):part.arrayBuffer().then(copy);
        }});return {};
    }
    if(!engine||disposed)throw closed();
    switch(message.op){
        case 'openBlob':case 'openSource':{
            if(handles.size>=64||nextHandle>0x7fffffff)throw new MediaEngineError('Limit','Too many media resources');
            const id=nextHandle++;
            if(message.op==='openBlob'){if(!(message.blob instanceof Blob))throw new MediaEngineError('InvalidInput','Media input must be a Blob');blobs.set(id,message.blob);}
            else {if(!Number.isSafeInteger(message.size)||message.size<0)throw new MediaEngineError('InvalidInput','Invalid media source size');sources.set(id,{main:message.sourceId,size:message.size});}
            let native=null;
            try {const value=await engine.open(id,message.op==='openBlob'?message.blob.size:message.size,message.options);native=value.native;
                const info=JSON.parse(value.info);if(!Number.isInteger(info.channels)||info.channels<1||info.channels>8)throw new MediaEngineError('Internal','Invalid media channels');
                handles.set(id,{native,channels:info.channels});return {handle:id,info:value.info};
            }catch(error){if(native!==null)engine.close(native);clearSource(id);throw error;}
        }
        case 'read':{const value=resource(message.handle);return engine.read(value.native,message.frames,value.channels);}
        case 'seek':return engine.seek(resource(message.handle).native,message.frame);
        case 'closeDecoder':{
            if(handles.has(message.handle)){engine.close(resource(message.handle).native);handles.delete(message.handle);clearSource(message.handle);}return {};
        }
        case 'dispose':{
            let failure=null;
            for(const [id,value]of handles){try{engine.close(value.native);}catch(error){failure??=error;}clearSource(id);}
            handles.clear();cache.clear();cachedBytes=0;disposed=true;engine=null;
            for(const read of reads.values())read.reject(closed());reads.clear();if(failure)throw failure;return {};
        }
        default:throw new MediaEngineError('InvalidInput','Unknown media worker operation');
    }
}
let operations=Promise.resolve();
self.onmessage=({data})=>{
    if(data?.op==='sourceReply'){
        const request=reads.get(data.readId);if(!request)return;reads.delete(data.readId);
        if(!data.ok)request.reject(new MediaEngineError(data.kind??'Io',String(data.message??'Media source failed')));
        else {const bytes=new Uint8Array(data.bytes);if(bytes.length!==request.length)request.reject(new MediaEngineError('Decode','Media source was truncated'));else request.resolve(bytes);}return;
    }
    if(!data||!Number.isInteger(data.id)||data.id<=0)return;
    operations=operations.then(async()=>{
        try {const result=await invoke(data);self.postMessage({id:data.id,ok:true,result},result.pcm?[result.pcm.buffer]:[]);}
        catch(error){self.postMessage({id:data.id,ok:false,error:{kind:String(error.kind??'Internal'),message:String(error.message??error)}});}
    });
};
