import {check,pattern,pixels,AudioWindow,TONES,RATE,WIDTH,HEIGHT} from './oracle.mjs';
const config=await (await fetch('/config',{cache:'no-store'})).json();
const sleep=ms=>new Promise(resolve=>setTimeout(resolve,ms));
const allowedKinds=new Set(['Closed','Configuration','Backend','Limit','Unavailable','PermissionDenied','Device','ActivationRequired']);
const safe=error=>error?.gateCode&&/^[A-Za-z0-9]{1,80}$/.test(error.gateCode)?error.gateCode:allowedKinds.has(error?.kind)?'Browser'+error.kind:'BrowserBackend';
async function bounded(promise,code,milliseconds=10000){let timer;try{return await Promise.race([promise,new Promise((_,reject)=>{timer=setTimeout(()=>reject(Object.assign(new Error(code),{gateCode:code})),milliseconds);})]);}finally{clearTimeout(timer);}}
async function rpc(value){
  const controller=new AbortController(),timer=setTimeout(()=>controller.abort(),12000);
  try{const response=await fetch('/rpc',{method:'POST',headers:{'Content-Type':'application/json','X-NativeKit-Interop':config.token},body:JSON.stringify(value),signal:controller.signal});const reply=await response.json();check(reply.ok===true,typeof reply.code==='string'&&/^[A-Za-z0-9]{1,80}$/.test(reply.code)?reply.code:'FixtureReply');return reply.value;}finally{clearTimeout(timer);}
}
function reply(json){const value=JSON.parse(json);if(value.ok!==true)throw {kind:allowedKinds.has(value.kind)?value.kind:'Backend'};return value.value;}
function credentials(description){check(description&&typeof description.sdp==='string','DescriptionLayout');const values=new Set(description.sdp.split(/\r?\n/).filter(line=>line.startsWith('a=ice-ufrag:')).map(line=>line.slice(12).trim()));check(values.size>0&&[...values].every(value=>value.length>0),'MissingIceCredentials');return values;}
function changed(before,after){return [...after].every(value=>!before.has(value));}
const stateKeys=['connection','ice','gathering','signaling'];
function stateOnly(value){return Object.fromEntries(stateKeys.map(key=>[key,value[key]]));}
function codecMimes(value){const result=new Set(),pending=[value];for(let n=0;n<4096&&pending.length;n++){const item=pending.pop();if(Array.isArray(item)){pending.push(...item.slice(0,1024));continue;}if(item&&typeof item==='object')for(const [key,body]of Object.entries(item)){if((key==='mimeType'||key==='mime_type')&&typeof body==='string'&&/^(audio|video)\/[A-Za-z0-9._-]{1,48}$/i.test(body))result.add(body);else if(body&&typeof body==='object')pending.push(body);}}return [...result].sort();}
let openWebRtc,current=null;
class Pair{
  constructor(runtime,peer){this.runtime=runtime;this.peer=peer;this.remoteAudio=null;this.remoteVideo=null;this.pendingNative=[];this.pendingBrowser=[];this.ready=false;this.stop=false;this.failure=null;this.delivery=Promise.resolve();this.delivering=false;this.nativeIce=0;this.browserIce=0;this.initialNativeIce=0;this.initialBrowserIce=0;this.accepted=0;this.sent=0;this.cursor=0;this.phase=0;this.running=false;this.producer=null;this.window=new AudioWindow();this.rgba=false;this.frames=0;this.retained=null;this.restart={performed:false,nativeCredentialsChanged:false,browserCredentialsChanged:false,newNativeIce:0,newBrowserIce:0};}
  async br(request){return reply(await bounded(this.runtime.request(JSON.stringify({...request,peer:this.peer})),'BrowserOperationDeadline'));}
  async nr(request){return rpc({op:'request',request});}
  healthy(){check(!this.failure,this.failure||'BackgroundFailure');}
  async wait(code,predicate){const deadline=performance.now()+30000;while(true){this.healthy();if(await predicate())return;check(performance.now()<deadline,code);await sleep(20);}}
  event(event,fromNative){
    if(!event)return;
    if(event.type==='error')throw Object.assign(new Error('PeerEvent'),{gateCode:(fromNative?'NativePeer':'BrowserPeer')+(allowedKinds.has(event.kind)?event.kind:'Backend')});
    if(event.type==='closed')throw Object.assign(new Error('PeerClosed'),{gateCode:fromNative?'NativeClosed':'BrowserClosed'});
    if(event.type==='ice'){const queue=fromNative?this.pendingNative:this.pendingBrowser;check(queue.length<256,'CandidateQueueBound');queue.push(event.candidate);}
    if(!fromNative&&event.type==='track'&&event.local===false){if(event.kind==='audio')this.remoteAudio=event.track;else if(event.kind==='video')this.remoteVideo=event.track;}
  }
  flush(){
    if(this.delivering||!this.ready)return this.delivery;
    this.delivering=true;
    this.delivery=(async()=>{try{while(this.ready&&(this.pendingNative.length||this.pendingBrowser.length)){if(this.pendingNative.length){const candidate=this.pendingNative.shift();await this.br({op:'ice',candidate});if(candidate!==null)this.nativeIce++;}if(this.ready&&this.pendingBrowser.length){const candidate=this.pendingBrowser.shift();await this.nr({op:'ice',candidate});if(candidate!==null)this.browserIce++;}}}finally{this.delivering=false;}})();
    return this.delivery;
  }
  startSignaling(){
    this.pump=(async()=>{try{while(!this.stop){for(const event of await rpc({op:'events'}))this.event(event,true);for(let n=0;n<256;n++){const event=JSON.parse(this.runtime.poll(this.peer));if(!event)break;this.event(event,false);}await this.flush();await sleep(10);}}catch(error){this.failure=safe(error);}})();
  }
  async negotiate(restart=false){
    this.ready=false;await this.delivery;this.healthy();
    if(restart)await this.nr({op:'restartIce'});
    const offer=await this.nr({op:'offer',iceRestart:restart});
    check(offer.type==='offer'&&/m=audio /.test(offer.sdp)&&/m=video /.test(offer.sdp)&&/opus\/48000/i.test(offer.sdp)&&/h264\/90000/i.test(offer.sdp),'NativeOfferMedia');
    const local=await this.nr({op:'localDescription',description:offer})||offer;
    await this.br({op:'remoteDescription',description:local});
    const answer=await this.br({op:'answer'});check(answer.type==='answer','BrowserAnswerType');
    const remote=await this.br({op:'localDescription',description:answer})||answer;
    await this.nr({op:'remoteDescription',description:remote});
    this.ready=true;
    return {native:credentials(offer),browser:credentials(answer)};
  }
  async connected(){await this.wait('IceDtlsDeadline',async()=>{const [native,browser]=await Promise.all([this.nr({op:'state'}),this.br({op:'state'})]);check(!['failed','closed'].includes(native.connection)&&!['failed','closed'].includes(browser.connection),'ConnectionFailed');return [native,browser].every(state=>state.connection==='connected'&&['connected','completed'].includes(state.ice));});
    if(config.relay)await this.wait('SelectedRelayPairDeadline',async()=>{
      const entries=await this.br({op:'stats'}),byId=new Map(entries.map(value=>[value.id,value]));
      const transports=entries.filter(value=>value.type==='transport'&&value.selectedCandidatePairId);
      if(!transports.length)return false;
      return transports.every(value=>{const pair=byId.get(value.selectedCandidatePairId);if(!pair||pair.state!=='succeeded')return false;
        return byId.get(pair.localCandidateId)?.candidateType==='relay'&&byId.get(pair.remoteCandidateId)?.candidateType==='relay';});
    });
  }
  async initialCandidates(){await this.wait('InitialCandidateDeadline',()=>this.nativeIce>0&&this.browserIce>0);this.initialNativeIce=this.nativeIce;this.initialBrowserIce=this.browserIce;}
  async gathered(){await this.wait('GatheringDeadline',async()=>{const [native,browser]=await Promise.all([this.nr({op:'state'}),this.br({op:'state'})]);return [native,browser].every(state=>['complete','completed'].includes(state.gathering))&&!this.pendingNative.length&&!this.pendingBrowser.length&&!this.delivering;});}
  async produce(){
    check(await this.br({op:'activate'})===true,'BrowserActivation');check(await this.nr({op:'activate'})===true,'NativeActivation');
    await rpc({op:'start',phase:0});this.running=true;
    this.producer=(async()=>{let iteration=0,next=performance.now();try{while(this.running){
      const samples=new Float32Array(960);for(let i=0;i<samples.length;i++)samples[i]=.25*Math.sin(2*Math.PI*TONES.browser[this.phase]*(this.cursor+i)/RATE);
      if(this.runtime.writeAudio(this.peer,this.audio,samples,1))this.accepted++;samples.fill(0);this.cursor+=960;
      if(iteration++%2===0){const rgba=pattern('browser',this.phase),lease=this.runtime.reserve(this.peer,this.video,rgba.length);check(lease,'BrowserInputBudget');try{this.runtime.writeVideo(this.peer,this.video,rgba,WIDTH,HEIGHT);this.sent++;rgba.fill(0);}finally{this.runtime.release(lease);}}
      next=Math.max(next+20,performance.now());await sleep(Math.max(0,next-performance.now()));
    }}catch(error){this.failure=safe(error);}})();
  }
  async receivePhase(phase){
    this.window=new AudioWindow();this.rgba=false;this.frames=0;
    await this.wait('DecodedMediaPhase'+phase,async()=>{
      if(this.remoteAudio)for(let n=0;n<4;n++){const block=this.runtime.readAudio(this.peer,this.remoteAudio);if(!block)break;try{this.window.add(block);}finally{this.runtime.release(block.lease);}}
      if(this.remoteVideo){const frame=this.runtime.readVideo(this.peer,this.remoteVideo);if(frame){try{check(!frame.error,'BrowserRemoteFrameError');this.frames++;if(pixels(frame,'native',phase)){this.rgba=true;if(this.retained===null)this.retained=frame.rgba.slice();}}finally{this.runtime.release(frame.lease);}}}
      const audio=this.window.measure(TONES.native[phase]),native=await rpc({op:'status'});
      if(!audio||!this.rgba||!native.audio||!native.rgba)return false;
      check(this.accepted>0&&this.sent>0&&native.acceptedPCM>0&&native.sentRGBA>0,'MissingProducerIngress');
      const state=stateOnly(await this.br({op:'state'}));
      await rpc({op:'phaseComplete',browser:{...audio,rgba:true,videoFrames:this.frames,state}});
      return true;
    });
  }
  async restartAndPhase(old){
    await this.gathered();const before=[this.nativeIce,this.browserIce];
    const fresh=await this.negotiate(true);
    check(changed(old.native,fresh.native)&&changed(old.browser,fresh.browser),'IceCredentialsUnchanged');
    await this.connected();await this.wait('RestartCandidateDeadline',()=>this.nativeIce>before[0]&&this.browserIce>before[1]);
    this.restart={performed:true,nativeCredentialsChanged:true,browserCredentialsChanged:true,newNativeIce:this.nativeIce-before[0],newBrowserIce:this.browserIce-before[1]};
    await rpc({op:'phase',phase:1});this.phase=1;await this.receivePhase(1);
    check(pixels({width:WIDTH,height:HEIGHT,rgba:this.retained},'native',0),'RetainedFrameMutated');
  }
  async closeVerified(){
    this.running=false;if(this.producer)await bounded(this.producer,'BrowserProducerJoinDeadline');this.healthy();
    const browserCounts=[this.accepted,this.sent],nativeCounts=await rpc({op:'pause'});await sleep(150);
    const native=await rpc({op:'status'});check(this.accepted===browserCounts[0]&&this.sent===browserCounts[1]&&native.acceptedPCM===nativeCounts[0]&&native.sentRGBA===nativeCounts[1],'ProducerWroteAfterJoin');
    this.stop=true;await bounded(this.pump,'SignalingJoinDeadline');await bounded(this.delivery,'CandidateJoinDeadline');this.healthy();
    await bounded(this.runtime.closePeer(this.peer),'BrowserPeerCloseDeadline');await bounded(this.runtime.closePeer(this.peer),'BrowserRepeatedPeerCloseDeadline');
    await bounded(this.runtime.close(),'BrowserRuntimeCloseDeadline');await bounded(this.runtime.close(),'BrowserRepeatedRuntimeCloseDeadline');
    const closed=JSON.parse(await this.runtime.request(JSON.stringify({op:'state',peer:this.peer})));check(closed.ok===false&&closed.kind==='Closed','BrowserRequestAfterClose');
    let rejected=false;try{this.runtime.writeAudio(this.peer,this.audio,new Float32Array(960),1);}catch(error){rejected=error.kind==='Closed';}check(rejected,'BrowserMediaAfterClose');
    await rpc({op:'close',browserClosed:true,browserProducerJoined:true,initialNativeIce:this.initialNativeIce,initialBrowserIce:this.initialBrowserIce,restart:this.restart});
  }
  async forceClose(){this.running=false;this.stop=true;try{if(this.producer)await bounded(this.producer,'BrowserCleanupDeadline');}catch{}try{if(this.pump)await bounded(this.pump,'BrowserCleanupDeadline');}catch{}try{await bounded(this.runtime.close(),'BrowserCleanupDeadline');}catch{}}
  async diagnostic(){let mimes=[],state={};try{mimes=codecMimes(await this.br({op:'stats'}));state=stateOnly(await this.br({op:'state'}));}catch{}return {codecMimes:mimes,state,acceptedPCM:this.accepted,sentRGBA:this.sent,receivedSamples:this.window.total,receivedRGBA:this.frames};}
}
try{
  check(isSecureContext&&globalThis.crypto?.subtle,'SecureContextRequired');
  const moduleBytes=await (await fetch('/nativekit/webrtc/nativekit-webrtc.mjs',{cache:'no-store'})).arrayBuffer();
  const hash=[...new Uint8Array(await crypto.subtle.digest('SHA-256',moduleBytes))].map(v=>v.toString(16).padStart(2,'0')).join('');check(hash===config.moduleSha256,'ServedModuleShaMismatch');
  ({openWebRtc}=await import('/nativekit/webrtc/nativekit-webrtc.mjs'));
  for(let round=0;round<2;round++){
    const opened=await rpc({op:'open'});check(opened.round===round,'ReopenOrder');
    const runtime=await bounded(openWebRtc(JSON.stringify(config.options)),'BrowserOpenDeadline');
    const peer=reply(await bounded(runtime.request(JSON.stringify({op:'peer',configuration:config.peerConfiguration||{iceServers:[],relayOnly:false}})),'BrowserPeerDeadline')).id;
    current=new Pair(runtime,peer);
    try{
      current.audio=(await current.br({op:'addAudio'})).id;current.video=(await current.br({op:'addVideo',width:WIDTH,height:HEIGHT,frameRate:25})).id;
      current.startSignaling();const initial=await current.negotiate();await current.connected();await current.initialCandidates();await current.produce();await current.receivePhase(0);
      if(round===0)await current.restartAndPhase(initial);
      await current.closeVerified();
    }finally{await current.forceClose();}
    current=null;
  }
  await rpc({op:'finish'});document.body.textContent='PASS: duplex native/Chrome PCM, RGBA, restart and joined reopen';
}catch(error){
  const code=safe(error),diagnostic=current?await current.diagnostic():{};
  if(current)await current.forceClose();
  try{await rpc({op:'fail',code,diagnostic});}catch{}
  document.body.textContent='FAIL: '+code+'; SDP, ICE and backend messages omitted';
}
