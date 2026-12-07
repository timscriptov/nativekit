@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.capture.browser

import kotlin.js.*
import org.khronos.webgl.Int8Array

internal external interface CapturePermissionReply : JsAny { val code: String; val message: String }
internal external interface CapturePermission : JsAny { val promise: Promise<CapturePermissionReply>; fun cancel() }
internal external interface CaptureFrame : JsAny { val width: Int; val height: Int; val bytes: Int8Array; val serial: Double }
internal external interface CaptureChunk : JsAny { val bytes: Int8Array?; val error: String?; val done: Boolean }
internal external interface CaptureStatus : JsAny { val duration: Double; val peak: Int; val error: String? }
internal external interface BrowserDevice : JsAny {
    fun frame(): CaptureFrame?
    fun status(): CaptureStatus
    fun start(mime: String)
    fun read(): Promise<CaptureChunk>
    fun pause(value: Boolean)
    fun finish()
    fun waveform(): Int8Array
    fun close(): Promise<JsAny?>
}
internal external interface CaptureDom : JsAny {
    val features: Int
    fun mime(video: Boolean): String
    fun prepare(camera: Boolean, audio: Boolean, rear: Boolean): CapturePermission
    fun take(camera: Boolean, audio: Boolean, rear: Boolean): BrowserDevice
    fun active(value: Boolean)
    fun close()
}

internal fun captureDom(rootId: String, storage: Boolean, changed: () -> Unit): CaptureDom = js("""{
    let root=document.getElementById(rootId),notifyOwner=changed;
    if(!root)throw new Error('Capture window is missing');
    const devices=new Set();let active=false,closed=false,prepared=null,pending=null,cameras=0;
    const available=!!globalThis.isSecureContext&&typeof navigator.mediaDevices?.getUserMedia==='function';
    const stop=stream=>stream?.getTracks().forEach(track=>track.stop());
    const mime=video=>{
        if(!storage||typeof MediaRecorder==='undefined')return '';
        const formats=video?['video/webm;codecs=vp8,opus','video/webm;codecs=vp9,opus','video/mp4;codecs=avc1.42E01E,mp4a.40.2','video/mp4']:
            ['audio/webm;codecs=opus','audio/ogg;codecs=opus','audio/mp4'];
        return formats.find(type=>MediaRecorder.isTypeSupported(type))||'';
    };
    function discard(){pending?.cancel();pending=null;stop(prepared?.stream);prepared=null;}
    function prepare(camera,audio,rear){
        discard();let resolve,cancelled=false,owned=[];
        const promise=new Promise(yes=>{resolve=yes;});
        const reply=(code,message='')=>resolve({code,message});
        const operation={promise,cancel(){cancelled=true;owned.forEach(track=>track.stop());owned=[];
            if(prepared?.operation===operation)prepared=null;if(pending===operation)pending=null;reply('Inactive','Capture request was cancelled');}};
        pending=operation;
        if(closed||!active){operation.cancel();return operation;}
        if(!available){reply('Unsupported','Camera and microphone require a secure browser context');pending=null;return operation;}
        // Keep the already selected camera alive while the microphone permission prompt is open.
        if(camera){for(const device of devices){const track=device.stream.getVideoTracks()[0];
            if(!device.closed&&device.rear===rear&&track?.readyState==='live'){owned.push(track.clone());break;}}}
        const needVideo=camera&&!owned.some(track=>track.kind==='video');
        const request=needVideo||audio?navigator.mediaDevices.getUserMedia({
            video:needVideo?{facingMode:{ideal:rear?'environment':'user'},width:{ideal:640},height:{ideal:480},frameRate:{ideal:24}}:false,
            audio:audio?{echoCancellation:true,noiseSuppression:true}:false,
        }):Promise.resolve(null);
        request.then(async stream=>{
            if(cancelled||closed||!active){stop(stream);operation.cancel();return;}
            if(stream)owned.push(...stream.getTracks());
            if(camera&&!owned.some(track=>track.kind==='video'&&track.readyState==='live')||audio&&!owned.some(track=>track.kind==='audio'&&track.readyState==='live'))
                throw new Error('Capture device returned no live track');
            try{cameras=(await navigator.mediaDevices.enumerateDevices()).filter(item=>item.kind==='videoinput').length;}catch(_){}
            if(cancelled||closed||!active){operation.cancel();return;}
            prepared={stream:new MediaStream(owned),camera,audio,rear,operation};pending=null;reply('ok');notifyOwner?.();
        }).catch(error=>{
            owned.forEach(track=>track.stop());owned=[];if(pending===operation)pending=null;
            const code=error.name==='NotAllowedError'||error.name==='SecurityError'?'PermissionDenied':
                error.name==='NotFoundError'?'Unsupported':error.name==='OverconstrainedError'?'Configuration':'Device';
            reply(code,error.message||'Cannot open capture device');
        });
        return operation;
    }
    function take(camera,audio,rear){
        if(closed||!active||!prepared||prepared.camera!==camera||prepared.audio!==audio||camera&&prepared.rear!==rear)
            throw new Error('Capture request has no prepared stream');
        const stream=prepared.stream;prepared=null;
        let isClosed=false,error=null,video=null,canvas=null,context=null,lastFrame=-1,serial=0;
        let recorder=null,started=0,pausedAt=0,pausedTotal=0,paused=false,stopping=false,ended=false,stopTimer=0;
        let audioContext=null,source=null,analyser=null,samples=null,peak=0,wave=[],waveAt=0;
        let queue=[],queued=0,headOffset=0,reading=false,wake=null,cleanup=null;
        const now=()=>performance.now();
        const duration=()=>started?Math.max(0,(paused?pausedAt:now())-started-pausedTotal):0;
        const notify=()=>{const fn=wake;wake=null;fn?.();};
        const fail=reason=>{if(isClosed||error)return;error=String(reason||'Capture failed');stop(stream);
            if(recorder&&recorder.state!=='inactive'){try{recorder.stop();}catch(_){}}
            notify();};
        const trackEnded=()=>fail('Capture device stopped');
        stream.getTracks().forEach(track=>track.addEventListener('ended',trackEnded));
        if(camera){
            video=document.createElement('video');video.muted=true;video.autoplay=true;video.playsInline=true;
            video.setAttribute('aria-hidden','true');video.tabIndex=-1;
            video.style.cssText='position:absolute;width:1px;height:1px;left:-10000px;pointer-events:none;';
            video.srcObject=stream;root.appendChild(video);video.play().catch(fail);
            canvas=document.createElement('canvas');context=canvas.getContext('2d',{alpha:false,willReadFrequently:true});
            if(!context){stop(stream);video.remove();throw new Error('Camera preview canvas is unavailable');}
        }
        function close(){
            if(cleanup)return cleanup;
            isClosed=true;clearTimeout(stopTimer);stop(stream);
            stream.getTracks().forEach(track=>track.removeEventListener('ended',trackEnded));
            if(recorder){recorder.ondataavailable=null;recorder.onstop=null;recorder.onerror=null;recorder.onstart=null;
                if(recorder.state!=='inactive'){try{recorder.stop();}catch(_){}}}
            queue=[];queued=0;headOffset=0;ended=true;notify();
            if(video){video.pause();video.srcObject=null;video.remove();video=null;}
            if(canvas){canvas.width=0;canvas.height=0;canvas=null;context=null;}
            source?.disconnect();source=null;analyser?.disconnect();analyser=null;samples=null;
            cleanup=audioContext?audioContext.close().catch(()=>{}).then(()=>null):Promise.resolve(null);
            audioContext=null;devices.delete(device);return cleanup;
        }
        const device={stream,rear,get closed(){return isClosed;},close,
            frame(){
                if(isClosed||!video||video.readyState<2||video.currentTime===lastFrame)return null;
                const w=video.videoWidth,h=video.videoHeight;if(!w||!h)return null;
                if(!Number.isFinite(w)||!Number.isFinite(h)||w>16384||h>16384){fail('Invalid camera dimensions');return null;}
                const scale=Math.min(1,1280/Math.max(w,h)),width=Math.max(1,Math.round(w*scale)),height=Math.max(1,Math.round(h*scale));
                if(canvas.width!==width||canvas.height!==height){canvas.width=width;canvas.height=height;}
                context.setTransform(1,0,0,1,0,0);
                const front=stream.getVideoTracks()[0]?.getSettings().facingMode==='user'||!rear;
                if(front){context.translate(width,0);context.scale(-1,1);}
                context.drawImage(video,0,0,width,height);lastFrame=video.currentTime;
                const image=context.getImageData(0,0,width,height);if(++serial>Number.MAX_SAFE_INTEGER)throw new Error('Frame sequence exhausted');
                return {width,height,bytes:new Int8Array(image.data.buffer),serial};
            },
            status(){
                if(!isClosed&&analyser&&!paused&&audioContext?.state==='running'){
                    analyser.getFloatTimeDomainData(samples);peak=0;for(const value of samples)peak=Math.max(peak,Math.min(32767,Math.round(Math.abs(value)*32767)));
                }else peak=0;
                const time=duration();if(started&&!paused&&time-waveAt>=100){waveAt=time;wave.push(Math.min(127,Math.round(peak/258)));
                    if(wave.length>1200){const next=[];for(let i=0;i<wave.length;i+=2)next.push(Math.max(wave[i],wave[i+1]||0));wave=next;}}
                return {duration:time,peak,error};
            },
            start(type){
                if(isClosed||recorder)throw new Error('Recording is not available');
                recorder=new MediaRecorder(stream,{mimeType:type,audioBitsPerSecond:64000,...(camera?{videoBitsPerSecond:2000000}:{})});
                recorder.onstart=()=>{if(!isClosed)started=now();};
                recorder.onerror=event=>fail(event.error?.message||'Browser encoder failed');
                recorder.ondataavailable=event=>{
                    if(isClosed||error||!event.data.size)return;
                    if(event.data.size>8*1024*1024||queued+event.data.size>8*1024*1024||queue.length>=32){fail('Recording storage could not keep up');return;}
                    queue.push(event.data);queued+=event.data.size;notify();
                };
                recorder.onstop=()=>{clearTimeout(stopTimer);ended=true;if(!stopping&&!isClosed)fail('Browser stopped recording');notify();};
                try{
                    const Audio=globalThis.AudioContext||globalThis.webkitAudioContext;
                    if(Audio){audioContext=new Audio();source=audioContext.createMediaStreamSource(stream);analyser=audioContext.createAnalyser();
                        analyser.fftSize=1024;samples=new Float32Array(analyser.fftSize);source.connect(analyser);audioContext.resume().catch(()=>{});}
                }catch(_){source?.disconnect();source=null;analyser=null;audioContext?.close().catch(()=>{});audioContext=null;}
                recorder.start(250);
            },
            async read(){
                if(reading)throw new Error('Recording has more than one storage reader');reading=true;
                try{
                    while(!isClosed&&!error&&!ended&&!queue.length)await new Promise(yes=>{wake=yes;});
                    if(isClosed||error)return {bytes:null,error:error||'Recording was cancelled',done:true};
                    if(!queue.length)return {bytes:null,error:null,done:true};
                    const blob=queue[0],size=Math.min(65536,blob.size-headOffset);
                    const bytes=new Int8Array(await blob.slice(headOffset,headOffset+size).arrayBuffer());
                    if(isClosed||error)return {bytes:null,error:error||'Recording was cancelled',done:true};
                    if(bytes.length!==size){fail('Browser returned a truncated recording block');return {bytes:null,error,done:true};}
                    headOffset+=size;if(headOffset===blob.size){queued-=blob.size;queue.shift();headOffset=0;}
                    return {bytes,error:null,done:false};
                }finally{reading=false;}
            },
            pause(value){
                if(isClosed||!recorder||stopping||recorder.state==='inactive')throw new Error('Recording is not active');
                if(value===paused)return;
                if(value){recorder.pause();pausedAt=now();}else{recorder.resume();pausedTotal+=now()-pausedAt;}
                paused=value;stream.getAudioTracks().forEach(track=>{track.enabled=!value;});
            },
            finish(){
                if(isClosed||!recorder||stopping)throw new Error('Recording is not active');
                stopping=true;if(!paused){pausedAt=now();paused=true;}
                if(recorder.state!=='inactive')recorder.stop();
                stop(stream);stopTimer=setTimeout(()=>fail('Browser encoder did not finish'),10000);
            },
            waveform(){return Int8Array.from(wave);},
        };
        devices.add(device);return device;
    }
    return {get features(){if(!available||closed)return 0;const audio=!!mime(false),video=!!mime(true);
            const pause=typeof globalThis.MediaRecorder?.prototype.pause==='function'&&typeof globalThis.MediaRecorder?.prototype.resume==='function';
            return 1|(audio?2:0)|(video?4:0)|(cameras>1?8:0)|(pause?16:0);},mime,prepare,take,
        active(value){active=value;if(!value){discard();for(const device of [...devices])device.close();}},
        close(){if(closed)return;closed=true;active=false;discard();for(const device of [...devices])device.close();root=null;notifyOwner=null;},
    };
}""")

internal fun encodeJpeg(bytes: Int8Array, width: Int, height: Int): Promise<Int8Array> = js("""(async()=>{
    if(width<1||height<1||width>1280||height>1280||bytes.length!==width*height*4)throw new Error('Invalid owned photo frame');
    const canvas=document.createElement('canvas');canvas.width=width;canvas.height=height;
    try{
        const context=canvas.getContext('2d');if(!context)throw new Error('JPEG canvas is unavailable');
        context.putImageData(new ImageData(new Uint8ClampedArray(bytes.buffer,bytes.byteOffset,bytes.byteLength),width,height),0,0);
        const blob=await new Promise((resolve,reject)=>canvas.toBlob(value=>value?resolve(value):reject(new Error('JPEG encoding failed')),'image/jpeg',0.9));
        return new Int8Array(await blob.arrayBuffer());
    }finally{canvas.width=0;canvas.height=0;}
})()""")
