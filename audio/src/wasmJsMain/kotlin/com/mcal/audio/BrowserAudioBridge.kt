@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.audio
import kotlin.js.*
import org.khronos.webgl.Float32Array

internal external interface AudioJsResult : JsAny { val error: String? }
internal external interface AudioJsRead : JsAny {
    val data: Float32Array?; val frames: Int; val position: Double; val stamp: Double; val skipped: Double
}
internal external interface AudioJsStream : JsAny {
    fun opened(): Promise<AudioJsResult>
    fun state(): Int
    fun failure(): String?
    fun head(): String
    fun stats(): String
    fun write(data: Float32Array): Int
    fun read(frames: Int): AudioJsRead
    fun close(): Promise<JsAny?>
}
internal external interface AudioJsRuntime : JsAny {
    val available: Boolean; val input: Boolean; val inputSelection: Boolean; val outputSelection: Boolean
    fun devices(refresh: Boolean): Promise<JsString>
    fun stream(input: Boolean, options: String): AudioJsStream
    fun active(): Boolean
    fun activate(): Promise<JsBoolean>
    fun now(): Double
    fun close(): Promise<JsAny?>
}
internal fun browserAudioRuntime(maximumDevices: Int, changed: () -> Unit): AudioJsRuntime = makeBrowserAudio(maximumDevices, workletSource(), changed)

private fun makeBrowserAudio(maximumDevices: Int, source: String, changed: () -> Unit): AudioJsRuntime = js("""{
    const Audio=globalThis.AudioContext||globalThis.webkitAudioContext;
    const available=!!(globalThis.isSecureContext&&Audio&&globalThis.AudioWorkletNode&&'audioWorklet' in Audio.prototype);
    const input=available&&typeof navigator.mediaDevices?.getUserMedia==='function';
    const inputSelection=input&&navigator.mediaDevices.getSupportedConstraints?.().deviceId===true;
    const outputSelection=available&&typeof Audio.prototype.setSinkId==='function';
    const origin=performance.now(),streams=new Set();let closed=false,generation=0,cached=null;
    const now=()=>Math.round((performance.now()-origin)*1000000);
    const deviceChanged=()=>{if(!closed){cached=null;changed();}};
    navigator.mediaDevices?.addEventListener?.('devicechange',deviceChanged);
    const error=(kind,message)=>JSON.stringify({kind,message});
    const classify=e=>error(e?.name==='NotAllowedError'?'PermissionDenied':e?.name==='NotFoundError'?'NoDevice':
        e?.name==='NotReadableError'?'DeviceBusy':e?.name==='OverconstrainedError'?'Unsupported':
        e?.name==='NotSupportedError'||e?.name==='SecurityError'?'Unsupported':'Backend',String(e?.message||'Browser audio failed').slice(0,4096));
    async function devices(refresh){
        if(closed)throw new Error('Audio runtime is closed');
        if(cached&&!refresh)return cached;
        const entries=[{id:'web:output:default',name:'Default output',input:false,output:true,defaultInput:false,defaultOutput:true}];
        if(input)entries.push({id:'web:input:default',name:'Default microphone',input:true,output:false,defaultInput:true,defaultOutput:false});
        let truncated=false;
        if(navigator.mediaDevices?.enumerateDevices){
            for(const d of await navigator.mediaDevices.enumerateDevices()){
                if(d.kind!=='audioinput'&&d.kind!=='audiooutput'||!d.deviceId||d.deviceId==='default')continue;
                if(entries.length>=maximumDevices){truncated=true;break;}
                const capture=d.kind==='audioinput',id='web:'+(capture?'input:':'output:')+d.deviceId;
                if(id.length>4096)continue;
                entries.push({id,name:(d.label||(capture?'Microphone':'Audio output')).slice(0,512),input:capture,output:!capture,defaultInput:false,defaultOutput:false});
            }
        }
        if(closed)throw new Error('Audio runtime is closed');
        if(entries.length>maximumDevices){entries.length=maximumDevices;truncated=true;}
        cached=JSON.stringify({generation:++generation,host:'WebAudio',devices:entries,truncated});return cached;
    }
    function stream(capture,optionsJson){
        const options=JSON.parse(optionsJson),capacity=options.queueFrames;
        let phase=0,failure=null,context=null,node=null,media=null,mediaSource=null,head=null,stopped=false,cleaning=null;
        let notify=changed,resolveOpen,initialized=false,clockBase=0;
        let channels=options.channels||(capture?1:2),rate=options.sampleRate||48000;
        let submitted=0,processed=0,deviceFrames=0,workletLost=0,mainLost=0,xruns=0,expected=0;
        let samples=null,positions=null,timestamps=null,readAt=0,writeAt=0,queued=0;
        const opened=new Promise(resolve=>{resolveOpen=resolve;});
        const signal=()=>{if(initialized)notify?.();};
        const stopMedia=()=>{for(const t of media?.getTracks()||[]){t.onended=null;t.stop();}};
        function cleanup(){
            if(cleaning)return cleaning;
            stopMedia();mediaSource?.disconnect();
            if(node){node.port.onmessage=null;node.onprocessorerror=null;try{node.port.postMessage({kind:'stop'});}catch(_){}node.port.close();node.disconnect();}
            if(context)context.onstatechange=null;
            cleaning=(context&&context.state!=='closed'?context.close().catch(()=>{}):Promise.resolve()).then(()=>{
                context=null;node=null;media=null;mediaSource=null;
            });return cleaning;
        }
        function fail(value){
            if(stopped||failure)return;failure=value;phase=5;resolveOpen({error:failure});signal();void cleanup();
        }
        const stream={
            opened:()=>opened,state:()=>phase,failure:()=>failure,head:()=>JSON.stringify(head),
            stats:()=>JSON.stringify({submittedFrames:submitted,processedFrames:processed,deviceFrames,lostFrames:workletLost+mainLost,xruns,
                latencyNanos:context?Math.round(((context.baseLatency||0)+(context.outputLatency||0))*1e9):0,clockNanos:now()}),
            write(data){
                if(stopped||failure||capture||phase===0)return -2;
                const count=Math.min(Math.floor(data.length/channels),capacity-(submitted-processed));
                if(count<=0)return 0;
                node.port.postMessage({kind:'output',data,frames:count},[data.buffer]);submitted+=count;return count;
            },
            read(maximum){
                if(stopped||failure||!capture||phase===0)return {data:null,frames:-2,position:0,stamp:0,skipped:0};
                if(!queued)return {data:null,frames:0,position:0,stamp:0,skipped:0};
                const first=positions[readAt],stamp=timestamps[readAt];let count=0;
                while(count<Math.min(maximum,queued)&&positions[(readAt+count)%capacity]===first+count)count++;
                const data=new Float32Array(count*channels);
                for(let f=0;f<count;f++)for(let c=0;c<channels;c++)data[f*channels+c]=samples[((readAt+f)%capacity)*channels+c];
                readAt=(readAt+count)%capacity;queued-=count;processed+=count;
                const skipped=Math.max(0,first-expected);expected=first+count;
                return {data,frames:count,position:first,stamp,skipped};
            },
            async activate(){if(stopped||failure)return false;if(!context)return true;
                try{await context.resume();return context.state==='running';}catch(_){return false;}},
            close(){
                if(stopped)return cleaning||Promise.resolve();stopped=true;if(!failure)phase=4;
                resolveOpen({error:failure||error('Closed','Audio stream was closed')});signal();notify=null;
                queued=0;samples=null;positions=null;timestamps=null;streams.delete(stream);return cleanup();
            },
        };
        streams.add(stream);initialized=true;
        void (async()=>{
            let moduleUrl=null;
            try{
                if(closed||!available){fail(error('Unsupported','AudioWorklet is unavailable'));return;}
                const prefix=capture?'web:input:':'web:output:';
                if(options.deviceId&&!options.deviceId.startsWith(prefix)){fail(error('InvalidInput','Device ID has the wrong audio direction'));return;}
                const device=options.deviceId?.slice(prefix.length)||'default';
                if(capture){
                    if(!input){fail(error('Unsupported','Browser microphone capture is unavailable'));return;}
                    if(device!=='default'&&!inputSelection){fail(error('Unsupported','Browser cannot select a microphone'));return;}
                    const acquired=await navigator.mediaDevices.getUserMedia({video:false,audio:{
                        echoCancellation:false,noiseSuppression:false,autoGainControl:false,
                        ...(device!=='default'?{deviceId:{exact:device}}:{}),
                        ...(options.channels?{channelCount:{exact:options.channels}}:{}),
                    }});
                    if(stopped){acquired.getTracks().forEach(t=>t.stop());return;}
                    media=acquired;deviceChanged();const track=media.getAudioTracks()[0];
                    if(!track){fail(error('NoDevice','Browser returned no microphone track'));return;}
                    if(device!=='default'&&track.getSettings().deviceId&&track.getSettings().deviceId!==device){fail(error('Unsupported','Browser did not honor the selected microphone'));return;}
                    channels=options.channels||Math.min(8,Math.max(1,track.getSettings().channelCount||1));
                    track.onended=()=>fail(error('DeviceLost','Microphone track ended'));
                }else if(device!=='default'&&!outputSelection){fail(error('Unsupported','Browser cannot select an output device'));return;}
                if(stopped)return;
                context=new Audio({...(options.sampleRate?{sampleRate:options.sampleRate}:{}),latencyHint:'interactive'});
                rate=context.sampleRate;
                if(options.sampleRate&&rate!==options.sampleRate){fail(error('Unsupported','Browser rejected the requested sample rate'));return;}
                if(channels>context.destination.maxChannelCount){fail(error('Unsupported','Browser rejected the requested channel count'));return;}
                if(!capture&&device!=='default')await context.setSinkId(device);
                if(stopped)return;
                moduleUrl=URL.createObjectURL(new Blob([source],{type:'text/javascript'}));
                await context.audioWorklet.addModule(moduleUrl);
                if(stopped)return;
                node=new AudioWorkletNode(context,'nativekit-pcm-v1',{numberOfInputs:capture?1:0,numberOfOutputs:1,
                    outputChannelCount:[channels],channelCount:channels,channelCountMode:'explicit',
                    processorOptions:{capture,channels,capacity,block:Math.min(capacity,512)}});
                clockBase=now()-Math.round(context.currentTime*1e9);
                if(capture){samples=new Float32Array(capacity*channels);positions=new Float64Array(capacity);timestamps=new Float64Array(capacity);}
                node.port.onmessage=event=>{
                    if(stopped||failure)return;const m=event.data;
                    if(m.kind==='progress'){deviceFrames=m.deviceFrames;workletLost=m.lost;xruns=m.xruns;if(!capture)processed=m.processed;signal();return;}
                    if(m.kind==='input'){
                        for(let f=0;f<m.frames;f++){
                            if(queued===capacity){mainLost++;continue;}
                            for(let c=0;c<channels;c++)samples[writeAt*channels+c]=m.data[f*channels+c];
                            positions[writeAt]=m.position+f;timestamps[writeAt]=Math.max(0,clockBase+Math.round((m.time+f/rate)*1e9));
                            writeAt=(writeAt+1)%capacity;queued++;submitted++;
                        }
                        node.port.postMessage({kind:'recycle',data:m.data},[m.data.buffer]);signal();
                    }
                };
                node.onprocessorerror=()=>fail(error('Backend','Audio worklet processor failed'));
                context.onstatechange=()=>{
                    if(stopped||failure||phase===0)return;
                    if(context.state==='closed'){fail(error('Interrupted','Browser closed the audio context'));return;}
                    if(context.state!=='running'&&capture&&phase===1){fail(error('Interrupted','Microphone was interrupted'));return;}
                    if(context.state==='running')clockBase=now()-Math.round(context.currentTime*1e9);
                    phase=context.state==='running'?1:2;signal();
                };
                if(capture){mediaSource=context.createMediaStreamSource(media);mediaSource.connect(node);}
                node.connect(context.destination);
                head={sampleRate:rate,channels,deviceId:capture?'web:input:'+(media.getAudioTracks()[0].getSettings().deviceId||device):'web:output:'+device,
                    queueFrames:capacity,callbackFrames:null};
                // Invoke resume now; an autoplay refusal leaves a visible Suspended state.
                context.resume().catch(()=>{});
                phase=context.state==='running'?1:2;resolveOpen({error:null});signal();
            }catch(e){if(!stopped)fail(classify(e));}
            finally{if(moduleUrl)URL.revokeObjectURL(moduleUrl);if(stopped)void cleanup();}
        })();
        return stream;
    }
    return {available,input,inputSelection,outputSelection,devices,stream,now,
        active(){return !closed&&[...streams].every(s=>s.state()===1);},
        async activate(){if(closed)return false;const results=await Promise.all([...streams].map(s=>s.activate()));return results.every(Boolean);},
        async close(){if(closed)return;closed=true;navigator.mediaDevices?.removeEventListener?.('devicechange',deviceChanged);await Promise.all([...streams].map(s=>s.close()));},
    };
}""")

private fun workletSource(): String = js("""`
class NativeKitPcm extends AudioWorkletProcessor {
    constructor(options){
        super();const p=options.processorOptions;
        this.capture=p.capture;this.channels=p.channels;this.capacity=p.capacity;this.block=p.block;this.stopped=false;
        this.deviceFrames=0;this.processed=0;this.lost=0;this.xruns=0;this.untilProgress=0;
        this.readAt=0;this.writeAt=0;this.queued=0;this.pool=[];this.packet=null;this.fill=0;this.packetPosition=0;this.packetTime=0;
        this.ring=this.capture?null:new Float32Array(this.capacity*this.channels);
        if(this.capture)for(let i=0;i<4;i++)this.pool.push(new Float32Array(this.block*this.channels));
        this.port.onmessage=event=>{
            const m=event.data;if(m.kind==='stop'){this.stopped=true;return;}
            if(this.stopped)return;
            if(m.kind==='recycle'){this.pool.push(m.data);return;}
            if(m.kind==='output'){
                for(let f=0;f<m.frames;f++){
                    if(this.queued===this.capacity){this.lost++;continue;}
                    for(let c=0;c<this.channels;c++){const value=m.data[f*this.channels+c];this.ring[this.writeAt*this.channels+c]=Number.isFinite(value)?Math.max(-1,Math.min(1,value)):0;}
                    this.writeAt=(this.writeAt+1)%this.capacity;this.queued++;
                }
            }
        };
    }
    process(inputs,outputs){
        if(this.stopped)return false;
        const output=outputs[0],length=output[0]?.length||128;
        for(let c=0;c<output.length;c++)output[c].fill(0);
        const input=inputs[0];
        for(let f=0;f<length;f++){
            if(this.capture){
                if(!this.packet&&this.pool.length){this.packet=this.pool.pop();this.fill=0;this.packetPosition=this.deviceFrames;this.packetTime=currentTime+f/sampleRate;}
                if(this.packet){
                    for(let c=0;c<this.channels;c++){const value=input?.[c]?.[f]||0;this.packet[this.fill*this.channels+c]=Math.max(-1,Math.min(1,value));}
                    if(++this.fill===this.block){this.port.postMessage({kind:'input',data:this.packet,frames:this.fill,position:this.packetPosition,time:this.packetTime},[this.packet.buffer]);this.packet=null;}
                }else this.lost++;
            }else if(this.queued){
                for(let c=0;c<this.channels;c++)output[c][f]=this.ring[this.readAt*this.channels+c];
                this.readAt=(this.readAt+1)%this.capacity;this.queued--;this.processed++;
            }else this.lost++;
            this.deviceFrames++;
        }
        this.untilProgress+=length;
        if(this.untilProgress>=512){this.untilProgress=0;this.port.postMessage({kind:'progress',deviceFrames:this.deviceFrames,processed:this.processed,lost:this.lost,xruns:this.xruns});}
        return true;
    }
}
registerProcessor('nativekit-pcm-v1',NativeKitPcm);
`""")
