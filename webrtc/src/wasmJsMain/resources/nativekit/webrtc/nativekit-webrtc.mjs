/* NativeKit browser WebRTC backend. No signaling servers or credentials are embedded. */
const MAX_JSON = 1024 * 1024;
const fail = (kind, message) => Object.assign(new Error(message), {kind});
const text = (value, limit=MAX_JSON) => {
  if (typeof value !== 'string' || value.length > limit || value.includes('\0')) throw fail('Configuration', 'Invalid bounded string');
  return value;
};
const result = value => JSON.stringify({ok:true, value});
const failed = error => JSON.stringify({ok:false, kind:error.kind || (error.name === 'NotAllowedError' ? 'PermissionDenied' : error.name === 'NotFoundError' ? 'Device' : 'Backend'), message:String(error.message || 'WebRTC operation failed').slice(0,4096)});
const state = peer => ({connection:peer.pc.connectionState, ice:peer.pc.iceConnectionState, gathering:peer.pc.iceGatheringState, signaling:peer.pc.signalingState});
export async function openWebRtc(optionsJson) {
  const options=JSON.parse(text(optionsJson));
  if (!globalThis.RTCPeerConnection || !globalThis.MediaStream) throw fail('Unavailable','Browser WebRTC is unavailable');
  const peers=new Map(); let nextPeer=1, closed=false;
  const maxPeers=options.maximumPeers, maxTracks=options.maximumTracksPerPeer, capacity=options.eventCapacity;
  if (!Number.isInteger(maxPeers) || maxPeers<1 || maxPeers>64 || !Number.isInteger(maxTracks) || maxTracks<1 || maxTracks>32 || !Number.isInteger(capacity) || capacity<8 || capacity>4096) throw fail('Configuration','Invalid WebRTC limits');
  const get=id => { const p=peers.get(id); if(!p || p.closed) throw fail('Closed','Peer connection is closed'); return p; };
  const stopTrack=t => { if(t.processor)t.processor.onaudioprocess=null;try { t.native.stop(); } catch {} try {t.processor?.disconnect();t.source?.disconnect();t.destination?.disconnect();} catch {} if(t.video){t.video.pause();t.video.srcObject=null;} if(t.audioElement){t.audioElement.pause();t.audioElement.srcObject=null;} };
  const dispose=p => {
    if(p.closed)return; p.closed=true;
    p.pc.onicecandidate=p.pc.onconnectionstatechange=p.pc.oniceconnectionstatechange=p.pc.onicegatheringstatechange=p.pc.onsignalingstatechange=p.pc.ontrack=p.pc.onnegotiationneeded=null;
    p.pc.close(); for(const t of p.tracks.values())stopTrack(t);p.tracks.clear();p.events.length=0;
    const context=p.context;p.context=null; return context?.close();
  };
  const enqueue=(p,event) => {
    if(p.closed)return;
    if(event.type==='state') { const index=p.events.findIndex(e=>e.type==='state');if(index>=0){p.events[index]=event;return;} }
    if(p.events.length>=capacity){p.overflow=true;void dispose(p);return;}
    p.events.push(event);
  };
  const context=p => p.context || (p.context=new AudioContext({sampleRate:48000,latencyHint:'interactive'}));
  function remote(p,track,receiver) {
    if(p.tracks.size>=maxTracks){enqueue(p,{type:'error',kind:'Limit',message:'Remote track limit exceeded'});void dispose(p);return;}
    const id=String(p.nextTrack++), t={native:track,local:false,receiver,audio:[],audioSamples:0,dropped:0};p.tracks.set(id,t);
    track.onended=()=>enqueue(p,{type:'trackEnded',track:id});
    if(track.kind==='video') {
      t.video=document.createElement('video');t.video.muted=true;t.video.autoplay=true;t.video.playsInline=true;
      t.video.srcObject=new MediaStream([track]);void t.video.play().catch(()=>{});
      t.canvas=document.createElement('canvas');
    }
    enqueue(p,{type:'track',track:id,kind:track.kind,local:false,label:track.label});
  }
  async function command(r) {
    if(closed)throw fail('Closed','WebRTC runtime is closed');
    if(r.op==='devices') {
      if(!navigator.mediaDevices?.enumerateDevices)throw fail('Unavailable','Device enumeration unavailable');
      return (await navigator.mediaDevices.enumerateDevices()).slice(0,256).map(d=>({id:d.deviceId,label:d.label,kind:d.kind,group:d.groupId}));
    }
    if(r.op==='peer') {
      if(peers.size>=maxPeers)throw fail('Limit','Peer connection limit exceeded');
      const config=r.configuration;
      if(!Array.isArray(config.iceServers)||config.iceServers.length>32)throw fail('Configuration','Invalid ICE server list');
      const pc=new RTCPeerConnection({iceServers:config.iceServers,iceTransportPolicy:config.relayOnly?'relay':'all',bundlePolicy:'max-bundle',rtcpMuxPolicy:'require'});
      const p={pc,events:[],tracks:new Map(),nextTrack:1,closed:false,overflow:false,context:null,serial:Promise.resolve()};const id=nextPeer++;peers.set(id,p);
      pc.onicecandidate=e=>enqueue(p,{type:'ice',candidate:e.candidate?e.candidate.toJSON():null});
      for(const event of ['connectionstatechange','iceconnectionstatechange','icegatheringstatechange','signalingstatechange'])pc['on'+event]=()=>enqueue(p,{type:'state',...state(p)});
      pc.onnegotiationneeded=()=>enqueue(p,{type:'negotiationNeeded'});pc.ontrack=e=>remote(p,e.track,e.receiver);
      return {id,...state(p)};
    }
    const p=get(r.peer), pc=p.pc;
    switch(r.op) {
      case 'offer': return await pc.createOffer({iceRestart:!!r.iceRestart});
      case 'answer': return await pc.createAnswer();
      case 'localDescription': await pc.setLocalDescription(r.description); return pc.localDescription?.toJSON() || null;
      case 'remoteDescription': await pc.setRemoteDescription(r.description); return null;
      case 'ice': await pc.addIceCandidate(r.candidate);return null;
      case 'restartIce': pc.restartIce();return null;
      case 'state': return state(p);
      case 'stats': {
        const report=await pc.getStats();const values=[];
        for(const entry of report.values()){if(values.length>=1024)break;values.push(entry);}
        const value=JSON.stringify(values);if(value.length>MAX_JSON)throw fail('Limit','Statistics response exceeded limit');return values;
      }
      case 'addDevice': {
        if(p.tracks.size>=maxTracks)throw fail('Limit','Track limit exceeded');
        if(!navigator.mediaDevices?.getUserMedia)throw fail('Unavailable','Device capture is unavailable');
        const c=r.kind==='audio'?{audio:r.deviceId?{deviceId:{exact:r.deviceId}}:true,video:false}:{audio:false,video:{width:{ideal:r.width||1280,max:1920},height:{ideal:r.height||720,max:1920},frameRate:{ideal:r.frameRate||30,max:60},...(r.deviceId?{deviceId:{exact:r.deviceId}}:{facingMode:r.rearCamera?'environment':'user'})}};
        const stream=await navigator.mediaDevices.getUserMedia(c);
        if(p.closed){stream.getTracks().forEach(t=>t.stop());throw fail('Closed','Peer closed during device permission');}
        let t;
        try {
          const native=stream.getTracks()[0];if(!native)throw fail('Device','Device returned no track');
          for(const extra of stream.getTracks().slice(1))extra.stop();
          const sender=pc.addTrack(native,stream),id=String(p.nextTrack++);t={native,sender,local:true};p.tracks.set(id,t);
          return {id,kind:native.kind,local:true,label:native.label};
        }catch(e){stream.getTracks().forEach(t=>t.stop());throw e;}
      }
      case 'addAudio': {
        if(p.tracks.size>=maxTracks)throw fail('Limit','Track limit exceeded');
        const ctx=context(p),destination=ctx.createMediaStreamDestination(),native=destination.stream.getAudioTracks()[0];
        const sender=pc.addTrack(native,destination.stream),id=String(p.nextTrack++);p.tracks.set(id,{native,sender,destination,local:true,nextAudio:0});
        return {id,kind:'audio',local:true,label:'SDK PCM'};
      }
      case 'addVideo': {
        if(p.tracks.size>=maxTracks)throw fail('Limit','Track limit exceeded');
        const canvas=document.createElement('canvas');canvas.width=r.width;canvas.height=r.height;
        if(!canvas.captureStream)throw fail('Unavailable','Canvas video tracks unavailable');
        const stream=canvas.captureStream(r.frameRate||30),native=stream.getVideoTracks()[0],sender=pc.addTrack(native,stream),id=String(p.nextTrack++);
        p.tracks.set(id,{native,sender,canvas,local:true});return {id,kind:'video',local:true,label:'SDK RGBA'};
      }
      case 'removeTrack': {const t=p.tracks.get(r.track);if(!t)return null;if(t.sender)pc.removeTrack(t.sender);stopTrack(t);p.tracks.delete(r.track);return null;}
      case 'enabled': {const t=p.tracks.get(r.track);if(!t)throw fail('Closed','Track is closed');t.native.enabled=r.enabled;return null;}
      case 'replaceDevice': {
        const t=p.tracks.get(r.track);if(!t?.sender)throw fail('Configuration','Track is not a local sender');
        const c=t.native.kind==='audio'?{audio:{deviceId:{exact:r.deviceId}},video:false}:{audio:false,video:{deviceId:{exact:r.deviceId}}};
        const stream=await navigator.mediaDevices.getUserMedia(c);const replacement=stream.getTracks()[0];
        try {if(p.closed)throw fail('Closed','Peer closed during device selection');await t.sender.replaceTrack(replacement);const old=t.native;t.native=replacement;old.stop();}
        catch(e){stream.getTracks().forEach(t=>t.stop());throw e;}return null;
      }
      case 'activate': await context(p).resume();return p.context.state==='running';
      case 'closePeer': await dispose(p);peers.delete(r.peer);return null;
      default: throw fail('Configuration','Unknown WebRTC operation');
    }
  }
  return {
    async request(json) {
      let r;try {r=JSON.parse(text(json));}catch(e){return failed(e);}
      // Each peer serializes mutations. Runtime close bypasses pending permission prompts.
      try {
        const p=r.peer?get(r.peer):null;
        if(!p)return result(await command(r));
        const pending=p.serial.then(()=>command(r));p.serial=pending.catch(()=>{});return result(await pending);
      }catch(e){return failed(e);}
    },
    poll(id) {
      const p=peers.get(id);if(!p)return JSON.stringify({type:'closed'});
      if(p.overflow)return JSON.stringify({type:'error',kind:'Limit',message:'Signaling event queue overflowed; peer closed'});
      return JSON.stringify(p.events.shift() || null);
    },
    writeAudio(id,track,samples,channels) {
      const p=get(id),t=p.tracks.get(track);if(!t?.destination)throw fail('Configuration','Track does not accept PCM');
      if(channels<1||channels>2||samples.length%channels||samples.length>4800*channels)throw fail('Configuration','Invalid PCM block');
      const ctx=context(p);if(ctx.state!=='running')throw fail('ActivationRequired','Audio requires user activation');
      const now=ctx.currentTime,start=Math.max(now,t.nextAudio);if(start-now>0.1)return false;
      const frames=samples.length/channels,buffer=ctx.createBuffer(channels,frames,48000);
      for(let c=0;c<channels;c++){const out=buffer.getChannelData(c);for(let n=0;n<frames;n++){const v=samples[n*channels+c];if(!Number.isFinite(v))throw fail('Configuration','Non-finite PCM');out[n]=Math.max(-1,Math.min(1,v));}}
      const node=ctx.createBufferSource();node.buffer=buffer;node.connect(t.destination);node.onended=()=>node.disconnect();node.start(start);t.nextAudio=start+frames/48000;return true;
    },
    readAudio(id,track) {
      const p=get(id),t=p.tracks.get(track);if(!t||t.local||t.native.kind!=='audio')throw fail('Configuration','Not a remote audio track');
      if(!t.processor) {
        const ctx=context(p),stream=new MediaStream([t.native]);
        // Some browsers only drive a received WebRTC audio track after a media
        // element consumes it. Keep this sink muted: SDK AudioOutput owns playback.
        t.audioElement=document.createElement('audio');t.audioElement.muted=true;t.audioElement.autoplay=true;
        t.audioElement.srcObject=stream;void t.audioElement.play().catch(()=>{});
        t.source=ctx.createMediaStreamSource(stream);
        // Bounded PCM extraction. The output is silent; SDK AudioOutput owns playback and routing.
        t.processor=ctx.createScriptProcessor(1024,2,2);
        t.processor.onaudioprocess=e=>{
          if(p.closed)return;const input=e.inputBuffer,channels=Math.min(2,input.numberOfChannels),frames=input.length,data=new Float32Array(frames*channels);
          for(let c=0;c<channels;c++){const ch=input.getChannelData(c);for(let n=0;n<frames;n++)data[n*channels+c]=ch[n];}
          while(t.audio.length>=4){const old=t.audio.shift();t.dropped+=old.samples.length/old.channels;}
          t.audio.push({samples:data,channels,sampleRate:input.sampleRate,timestampNanos:String(Math.round(e.playbackTime*1e9)),droppedFrames:t.dropped});
        };
        t.source.connect(t.processor);t.processor.connect(ctx.destination);
      }
      if(p.context.state!=='running')throw fail('ActivationRequired','Audio requires user activation');
      return t.audio.shift() || null;
    },
    writeVideo(id,track,rgba,width,height) {
      const p=get(id),t=p.tracks.get(track);if(!t?.canvas||!t.local)throw fail('Configuration','Track does not accept video');
      if(width!==t.canvas.width||height!==t.canvas.height||rgba.length!==width*height*4)throw fail('Configuration','Video dimensions changed');
      t.canvas.getContext('2d').putImageData(new ImageData(new Uint8ClampedArray(rgba),width,height),0,0);if(typeof t.native.requestFrame==='function')t.native.requestFrame();
    },
    readVideo(id,track) {
      const p=get(id),t=p.tracks.get(track);if(!t?.video)throw fail('Configuration','Not a remote video track');
      const v=t.video,w=v.videoWidth,h=v.videoHeight;if(!w||!h||v.readyState<2)return null;
      if(w>1920||h>1920||w*h>1920*1920)throw fail('Limit','Remote video frame exceeds configured bounds');
      t.canvas.width=w;t.canvas.height=h;const c=t.canvas.getContext('2d',{willReadFrequently:true});c.drawImage(v,0,0,w,h);
      return {width:w,height:h,rgba:new Uint8Array(c.getImageData(0,0,w,h).data.buffer),timestampNanos:String(Math.round(v.currentTime*1e9))};
    },
    async closePeer(id){const p=peers.get(id);if(p){await dispose(p);peers.delete(id);}},
    async close(){if(closed)return;closed=true;const pending=[];for(const p of peers.values())pending.push(dispose(p));peers.clear();await Promise.allSettled(pending);}
  };
}
