const encoder = new TextEncoder(), decoder = new TextDecoder('utf-8', {fatal:true});
const MAX_SAMPLES = 65536*8, WORKSPACE = MAX_SAMPLES*4+8256;
export class MediaEngineError extends Error {
    constructor(kind,message,cause) { super(message,{cause}); this.kind=kind; }
}
function safe(value, maximum=Number.MAX_SAFE_INTEGER) {
    if(!Number.isSafeInteger(value)||value<0||value>maximum) throw new MediaEngineError('InvalidInput','Invalid media integer'); return value;
}
export function createMediaEngine(module, host) {
    let instance, asynchronous=null, hostFailure=null;
    const memory=()=>instance.exports.memory.buffer;
    instance=new WebAssembly.Instance(module,{nativekit_media_host:{read_at(id,position,pointer,length) {
        if(asynchronous?.rewinding()) return asynchronous.restore();
        try {
            const value=host.read(id,safe(Number(position)),new Uint8Array(memory(),pointer>>>0,safe(length,65536)));
            if(value&&typeof value.then==='function') {
                if(!asynchronous) throw new MediaEngineError('Unsupported','Media driver lacks asynchronous byte-source support');
                return asynchronous.suspend(Promise.resolve(value).catch(error=>{hostFailure=error;return -1;}));
            }
            return value;
        } catch(error) {hostFailure=error;return -1;}
    }}});
    const api=instance.exports;
    if(api.nk_media_abi_version()!==1) throw new MediaEngineError('Unsupported','Unsupported media ABI');
    const pointer=api.nk_media_wasm_buffer(WORKSPACE)>>>0;
    if(!pointer) throw new MediaEngineError('Limit','Cannot allocate media workspace');
    if(!api.asyncify_get_state) throw new MediaEngineError('Unsupported','Media worker requires its Asyncify driver build');
    asynchronous=asyncCalls(api);
    const handleAt=pointer, readAt=pointer+16, jsonAt=pointer+64, pcmAt=pointer+8192;
    function check(status) {
        if(status>=0n) return status;
        if(hostFailure) throw new MediaEngineError(hostFailure.kind??'Io',String(hostFailure.message??hostFailure),hostFailure);
        const n=api.nk_media_error_copy_json(jsonAt,4096n);
        if(n<=0n||n>4096n) throw new MediaEngineError('Internal','Invalid media error length');
        const value=JSON.parse(decoder.decode(new Uint8Array(memory(),jsonAt,Number(n))));
        throw new MediaEngineError(value.kind,String(value.message));
    }
    function call(operation) { if(asynchronous.busy()) throw new MediaEngineError('Busy','Media engine is active'); hostFailure=null; return check(operation()); }
    async function readCall(operation) { hostFailure=null; return check(await asynchronous.run(operation)); }
    return Object.freeze({
        async openVideo(id,size,options) {
            safe(id,0x7fffffff);safe(size);const bytes=encoder.encode(options);
            if(bytes.length>8000)throw new MediaEngineError('Limit','Video options exceed their byte limit');
            new Uint8Array(memory(),jsonAt,bytes.length).set(bytes);
            await readCall(()=>api.nk_media_wasm_video_open(id,BigInt(size),jsonAt,bytes.length,handleAt));
            const handle=new DataView(memory()).getBigUint64(handleAt,true);
            try {
                const n=call(()=>api.nk_media_video_info_json(handle,jsonAt,8128n));
                if(n<=0n||n>8128n)throw new MediaEngineError('Internal','Invalid video metadata length');
                return {native:handle,info:decoder.decode(new Uint8Array(memory(),jsonAt,Number(n)))};
            }catch(error){try{call(()=>api.nk_media_video_destroy(handle));}catch(_){}throw error;}
        },
        beginVideo(handle){call(()=>api.nk_media_video_begin(handle));},
        async videoPacket(handle,maximum) {
            safe(maximum,16*1024*1024);
            if(asynchronous.busy())throw new MediaEngineError('Busy','Media engine is active');
            const at=api.nk_media_wasm_video_buffer(maximum+8256)>>>0;
            if(!at)throw new MediaEngineError('Limit','Cannot allocate encoded-video workspace');
            await readCall(()=>api.nk_media_video_read(handle,at+8192,BigInt(maximum),at));
            const view=new DataView(memory()),size=safe(Number(view.getBigUint64(at,true)),maximum);
            const key=view.getBigUint64(at+32,true),end=view.getBigUint64(at+40,true);
            if(key>1n||end>1n)throw new MediaEngineError('Internal','Invalid video packet flags');
            return {data:new Uint8Array(memory(),at+8192,size).slice(),pts:view.getBigInt64(at+8,true),dts:view.getBigInt64(at+16,true),
                duration:view.getBigUint64(at+24,true),key:key===1n,end:end===1n};
        },
        async seekVideo(handle,nanos) {
            const value=BigInt(nanos);if(value<0n||value>0x7fffffffffffffffn)throw new MediaEngineError('InvalidInput','Invalid video seek');
            await readCall(()=>api.nk_media_video_seek(handle,value,handleAt));
            return new DataView(memory()).getBigInt64(handleAt,true).toString();
        },
        closeVideo(handle){call(()=>api.nk_media_video_stop(handle));call(()=>api.nk_media_video_destroy(handle));},
        async open(id,size,options) {
            safe(id,0x7fffffff);safe(size);const bytes=encoder.encode(options);
            if(bytes.length>8000) throw new MediaEngineError('Limit','Media options exceed their byte limit');
            new Uint8Array(memory(),jsonAt,bytes.length).set(bytes);
            await readCall(()=>api.nk_media_wasm_open(id,BigInt(size),jsonAt,bytes.length,handleAt));
            const handle=new DataView(memory()).getBigUint64(handleAt,true);
            try {
                const n=call(()=>api.nk_media_decoder_info_json(handle,jsonAt,8192n-64n));
                if(n<=0n||n>8192n-64n) throw new MediaEngineError('Internal','Invalid media info length');
                return {native:handle,info:decoder.decode(new Uint8Array(memory(),jsonAt,Number(n)))};
            } catch(error) {try {call(()=>api.nk_media_decoder_destroy(handle));}catch(_){}throw error;}
        },
        async read(handle,frames,channels) {
            safe(frames,65536);safe(channels,8);
            await readCall(()=>api.nk_media_decoder_read(handle,pcmAt,BigInt(frames*channels),readAt));
            const view=new DataView(memory()),count=safe(Number(view.getBigUint64(readAt,true)),frames),end=view.getBigUint64(readAt+24,true);
            if(end>1n) throw new MediaEngineError('Internal','Invalid media EOF');
            return {frames:count,firstFrame:view.getBigUint64(readAt+8,true).toString(),nanos:view.getBigUint64(readAt+16,true).toString(),end:end===1n,
                pcm:new Float32Array(memory(),pcmAt,count*channels).slice()};
        },
        async seek(handle,frame) {
            const value=BigInt(frame);if(value<0n||value>0x7fffffffffffffffn) throw new MediaEngineError('InvalidInput','Invalid media seek');
            await readCall(()=>api.nk_media_decoder_seek(handle,value,handleAt));
            return {actual:new DataView(memory()).getBigUint64(handleAt,true).toString()};
        },
        close(handle) { call(()=>api.nk_media_decoder_stop(handle));call(()=>api.nk_media_decoder_destroy(handle)); },
    });
}
// The reserved stack is outside Rust allocator segments. No module call or workspace reuse
// is allowed while an imported asynchronous read has suspended the Wasm stack.
function asyncCalls(api) {
    const stack=api.memory.grow(17)*65536;let active=false,pending=null,value=0;
    return {
        busy:()=>active, rewinding:()=>api.asyncify_get_state()===2,
        restore(){api.asyncify_stop_rewind();pending=null;return value;},
        suspend(promise){
            if(!active||pending) throw new MediaEngineError('Internal','Invalid media async state');
            pending=promise;const view=new DataView(api.memory.buffer);
            view.setUint32(stack,stack+8,true);view.setUint32(stack+4,stack+17*65536,true);
            api.asyncify_start_unwind(stack);return 0;
        },
        async run(operation){
            if(active) throw new MediaEngineError('Busy','Media read is already active');active=true;
            try {let status=operation();
                while(api.asyncify_get_state()===1){api.asyncify_stop_unwind();value=await pending;api.asyncify_start_rewind(stack);status=operation();}
                if(api.asyncify_get_state()!==0) throw new MediaEngineError('Internal','Media async read did not finish');return status;
            } finally {active=false;}
        },
    };
}
