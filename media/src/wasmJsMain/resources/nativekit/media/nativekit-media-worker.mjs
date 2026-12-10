import {createMediaEngine,MediaEngineError} from './nativekit-media-engine.mjs';
import {VideoFrameColor} from './nativekit-video-color.mjs';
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
            let video=null;
            try {
                const value=await (message.video?engine.openVideo(id,message.op==='openBlob'?message.blob.size:message.size,message.options):engine.open(id,message.op==='openBlob'?message.blob.size:message.size,message.options));native=value.native;
                const info=JSON.parse(value.info);
                if(message.video){
                    const reopen=()=>engine.openVideo(id,message.op==='openBlob'?message.blob.size:message.size,message.options);
                    video=await VideoSession.open(native,info,message.preference??'Automatic',message.maximum??4,reopen);
                    handles.set(id,{get native(){return video.native;},video});
                }
                else {if(!Number.isInteger(info.channels)||info.channels<1||info.channels>8)throw new MediaEngineError('Internal','Invalid media channels');handles.set(id,{native,channels:info.channels});}
                return {handle:id,info:value.info};
            }catch(error){video?.close();if(native!==null)(message.video?engine.closeVideo(native):engine.close(native));clearSource(id);throw error;}
        }
        case 'read':{const value=resource(message.handle);return engine.read(value.native,message.frames,value.channels);}
        case 'seek':return engine.seek(resource(message.handle).native,message.frame);
        case 'readVideo':return resource(message.handle).video.read();
        case 'seekVideo':return resource(message.handle).video.seek(message.nanos);
        case 'closeDecoder':{
            if(handles.has(message.handle)){const value=resource(message.handle);value.video?.close();(value.video?engine.closeVideo(value.native):engine.close(value.native));handles.delete(message.handle);clearSource(message.handle);}return {};
        }
        case 'dispose':{
            let failure=null;
            for(const [id,value]of handles){try{value.video?.close();(value.video?engine.closeVideo(value.native):engine.close(value.native));}catch(error){failure??=error;}clearSource(id);}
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
        try {const result=await invoke(data);self.postMessage({id:data.id,ok:true,result},result.pcm?[result.pcm.buffer]:result.rgba?[result.rgba.buffer]:[]);}
        catch(error){self.postMessage({id:data.id,ok:false,error:{kind:String(error.kind??'Internal'),message:String(error.message??error)}});}
    });
};

class VideoSession {
    static async open(native,info,preference,maximum,reopen) {
        if([16,18].includes(info.color?.transfer))throw new MediaEngineError('Unsupported','HDR video output is not supported');
        if(typeof VideoDecoder!=='function'||typeof EncodedVideoChunk!=='function')throw new MediaEngineError('Unsupported','WebCodecs video decoding is unavailable');
        if(!Number.isInteger(maximum)||maximum<1||maximum>16||!['Automatic','PreferHardware','PreferSoftware'].includes(preference))throw new MediaEngineError('InvalidInput','Invalid video decoder options');
        const hardwareAcceleration={Automatic:'no-preference',PreferHardware:'prefer-hardware',PreferSoftware:'prefer-software'}[preference];
        let config={codec:info.codec_string,codedWidth:info.width,codedHeight:info.height,hardwareAcceleration,optimizeForLatency:true};
        if(info.description_hex){if(!/^(?:[0-9a-f]{2})+$/.test(info.description_hex))throw new MediaEngineError('Internal','Invalid codec description');config.description=Uint8Array.from(info.description_hex.match(/../g),v=>parseInt(v,16));}
        let support;try{support=await VideoDecoder.isConfigSupported(config);}catch(error){if(hardwareAcceleration==='no-preference')throw new MediaEngineError('Unsupported','Video codec configuration is unavailable',error);}
        if(!support?.supported&&hardwareAcceleration!=='no-preference'){
            config={...config,hardwareAcceleration:'no-preference'};
            try{support=await VideoDecoder.isConfigSupported(config);}catch(error){throw new MediaEngineError('Unsupported','Video codec configuration is unavailable',error);}
        }
        if(!support.supported)throw new MediaEngineError('Unsupported','Video codec configuration is unsupported');
        const value=new VideoSession(native,info,config,maximum,reopen);try{value.configure();return value;}catch(error){value.close();throw new MediaEngineError('Decode','Cannot initialize video decoder',error);}
    }
    constructor(native,info,config,maximum,reopen){this.native=native;this.info=info;this.config=config;this.maximum=maximum;this.reopen=reopen;this.softwareRetried=false;this.frames=[];this.failure=null;this.eof=false;this.flushed=false;this.flushing=false;this.pending=null;this.held=null;this.signal=null;this.submitted=0;this.produced=0;this.closed=false;this.generation=0;}
    configure(){
        const generation=++this.generation;
        this.decoder=new VideoDecoder({output:frame=>{
            if(this.closed||generation!==this.generation){frame.close();return;}
            this.produced++;
            if(frame.displayWidth!==this.info.width||frame.displayHeight!==this.info.height){frame.close();this.failure??=new MediaEngineError('FormatChanged','Decoded video dimensions changed');}
            // Frame-threaded decoders can dispatch a whole output batch in one
            // JS task. These host-owned surfaces have a separate bounded queue;
            // only one frame is converted into SDK-owned pixels for each read.
            else if(this.frames.length>=32){frame.close();this.failure??=new MediaEngineError('Limit',`Decoded host surface queue exceeds its frame limit (submitted=${this.submitted}, produced=${this.produced})`);}
            else this.frames.push(frame);
            this.signal?.();
        },error:error=>{if(!this.closed&&generation===this.generation){this.failure??=new MediaEngineError('Decode',String(error.message??error),error);this.signal?.();}}});
        this.decoder.configure(this.config);
        this.decoder.ondequeue=()=>{if(!this.closed&&generation===this.generation)this.signal?.();};
    }
    check(){if(this.closed)throw closed();if(this.failure)throw this.failure;}
    async next(){
        while(true){
            this.check();if(this.held){const frame=this.held;this.held=null;return frame;}if(this.frames.length)return this.frames.shift();if(this.flushed)return null;
            if(this.eof){
                // Drain output while flush is pending. Waiting for the entire flush
                // first would accumulate all delayed B-frames in the bounded queue.
                if(!this.flushing){this.flushing=true;const generation=this.generation;
                    this.decoder.flush().then(()=>{if(!this.closed&&generation===this.generation){this.flushed=true;this.signal?.();}},error=>{if(!this.closed&&generation===this.generation){this.failure??=new MediaEngineError('Decode','Cannot drain video decoder',error);this.signal?.();}});
                }
                await new Promise(resolve=>{this.signal=resolve;if(this.frames.length||this.failure||this.flushed)resolve();});this.signal=null;continue;
            }
            if(this.decoder.decodeQueueSize>=32){
                let timer;await new Promise(resolve=>{this.signal=resolve;timer=setTimeout(resolve,5);if(this.failure||this.frames.length||this.decoder.decodeQueueSize<32)resolve();});clearTimeout(timer);this.signal=null;continue;
            }
            const packet=this.pending??await engine.videoPacket(this.native,this.info.maximum_packet_bytes);this.pending=null;
            if(packet.end){this.eof=true;continue;}
            // A previous decode can finish while asynchronous source IO is pending.
            if(this.frames.length){this.pending=packet;continue;}
            const timestamp=Number(packet.pts/1000n),duration=Number(packet.duration/1000n);
            if(!Number.isSafeInteger(timestamp)||!Number.isSafeInteger(duration))throw new MediaEngineError('Limit','Video time exceeds exact browser range');
            this.decoder.decode(new EncodedVideoChunk({type:packet.key?'key':'delta',timestamp,...(duration>0?{duration}:{}),data:packet.data}));this.submitted++;
            // Give codec output tasks a turn; never fill an entire file in microtasks.
            let timer;
            await new Promise(resolve=>{this.signal=resolve;timer=setTimeout(resolve,0);if(this.frames.length||this.failure)resolve();});
            clearTimeout(timer);this.signal=null;
        }
    }
    async read(){
        engine.beginVideo(this.native);
        for(let attempt=0;attempt<2;attempt++){
            const frame=await this.next();if(!frame)return {end:true,rgba:new Uint8Array(0),nanos:'0',duration:'0'};
            let retryAt;
            try{
                const profile=VideoFrameColor.profile(frame,this.info),key=JSON.stringify(profile);
                if(key!==this.colorKey){this.color=new VideoFrameColor(profile);this.colorKey=key;}
                const rgba=await this.color.read(frame,this.info.width,this.info.height);
                this.check();return {end:false,rgba,nanos:(BigInt(frame.timestamp)*1000n).toString(),duration:(BigInt(frame.duration??0)*1000n).toString()};
            }catch(error){
                if(this.softwareRetried||this.config.hardwareAcceleration==='prefer-software'||!(error.retrySoftware||error.name==='NotSupportedError'))throw error;
                retryAt=BigInt(frame.timestamp)*1000n;
            }finally{frame.close();}
            await this.softwareFrame(retryAt);
        }
        throw new MediaEngineError('Unsupported','Cannot read software video frames');
    }
    async softwareFrame(target){
        // Some hardware surfaces are opaque to copyTo(). Reopen the same owned
        // source, then replay keyframe preroll; never return uncorrected pixels.
        this.check();this.softwareRetried=true;
        const opened=await this.reopen();
        let nextInfo;try{
            nextInfo=JSON.parse(opened.info);
            if(nextInfo.width!==this.info.width||nextInfo.height!==this.info.height||nextInfo.codec_string!==this.info.codec_string)throw new MediaEngineError('FormatChanged','Video source changed while selecting a readable decoder');
        }catch(error){engine.closeVideo(opened.native);throw error;}
        this.generation++;this.decoder.close();for(const frame of this.frames)frame.close();this.frames=[];this.held?.close();this.held=null;
        engine.closeVideo(this.native);this.native=opened.native;this.info=nextInfo;
        this.config={...this.config,hardwareAcceleration:'prefer-software'};
        this.pending=null;this.eof=false;this.flushed=false;this.flushing=false;this.submitted=0;this.produced=0;this.configure();
        if(target>=0n)await engine.seekVideo(this.native,target.toString());
        engine.beginVideo(this.native);
        while(true){const frame=await this.next();
            if(!frame)throw new MediaEngineError('Decode','Video frame was lost while selecting a readable decoder');
            if(BigInt(frame.timestamp)*1000n+BigInt(this.info.position_accuracy_nanos)>=target){this.held=frame;return;}
            frame.close();
        }
    }
    async seek(nanos){
        this.check();const target=BigInt(nanos);await engine.seekVideo(this.native,nanos);
        this.generation++;this.decoder.close();for(const frame of this.frames)frame.close();this.frames=[];this.held?.close();this.held=null;
        this.pending=null;this.eof=false;this.flushed=false;this.flushing=false;this.submitted=0;this.produced=0;this.configure();
        while(true){const frame=await this.next();if(!frame)return {actual:nanos};
            const actual=BigInt(frame.timestamp)*1000n;
            if(actual>=0n&&actual+BigInt(this.info.position_accuracy_nanos)>=target){this.held=frame;return {actual:actual.toString()};}frame.close();}
    }
    close(){if(this.closed)return;this.closed=true;this.generation++;this.signal?.();if(this.decoder&&this.decoder.state!=='closed')this.decoder.close();for(const frame of this.frames)frame.close();this.frames=[];this.held?.close();this.held=null;this.pending=null;this.color=null;this.colorKey=null;this.reopen=null;}
}
