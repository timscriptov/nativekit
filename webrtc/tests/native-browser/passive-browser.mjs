import {check,pattern,pixels,WIDTH,HEIGHT} from './oracle.mjs';
const config=await (await fetch('/config',{cache:'no-store'})).json();
const sleep=ms=>new Promise(resolve=>setTimeout(resolve,ms));
const bounded=async(promise,code)=>{let timer;try{return await Promise.race([promise,new Promise((_,reject)=>{timer=setTimeout(()=>reject(Object.assign(new Error(code),{gateCode:code})),15000);})]);}finally{clearTimeout(timer);}};
async function rpc(value){
  const response=await bounded(fetch('/rpc',{method:'POST',headers:{'Content-Type':'application/json','X-NativeKit-Interop':config.token},body:JSON.stringify(value)}),'RpcTimeout');
  const result=await response.json();check(result.ok===true,result.code||'FixtureReply');return result.value;
}
function reply(value){const result=JSON.parse(value);check(result.ok===true,'BrowserOperation');return result.value;}
function payloads(sdp,mime){
  return sdp.split(/\r?\n/).flatMap(line=>{const match=/^a=rtpmap:(\d+) ([^/]+)\/90000/i.exec(line);return match&&match[2].toLowerCase()===mime?[Number(match[1])]:[];});
}
function assertNativeH264(answer){
  const sdp=answer.sdp,types=payloads(sdp,'h264');check(types.length>0&&payloads(sdp,'vp8').length===0,'NativeDecodedCodec');
  for(const type of types){const line=sdp.split(/\r?\n/).find(value=>value.startsWith(`a=fmtp:${type} `));check(line&&/(?:^|[; ])packetization-mode=1(?:;|$)/i.test(line),'NativeH264Mode');}
}
const NativePC=globalThis.RTCPeerConnection;let latestPeer;
globalThis.RTCPeerConnection=class extends NativePC{constructor(...args){super(...args);latestPeer=this;}};
let runtime,peer,producer,pump,stopped=false,producerRunning=false,failure=null,remoteVideo=null;
const queues={native:[],browser:[]};let ready=false,delivery=Promise.resolve();
async function br(value){return reply(await bounded(runtime.request(JSON.stringify({...value,peer})),'BrowserOperationTimeout'));}
async function nr(value){return rpc({op:'request',request:value});}
function consume(event,native){
  if(!event)return;
  check(event.type!=='error'&&event.type!=='closed','PeerFailed');
  if(event.type==='ice'){const queue=native?queues.native:queues.browser;check(queue.length<256,'CandidateQueueBound');queue.push(event.candidate);}
  if(!native&&event.type==='track'&&event.kind==='video'&&!event.local)remoteVideo=event.track;
}
async function wait(code,fn){const until=performance.now()+30000;while(true){check(!failure,'BackgroundFailure');if(await fn())return;check(performance.now()<until,code);await sleep(20);}}
async function run(scenario){
  await rpc({op:'open',scenario});
  runtime=await bounded(openWebRtc(JSON.stringify(config.options)),'OpenTimeout');
  const mode=scenario==='browserDecoded'?'decoded':'automatic';
  peer=reply(await bounded(runtime.request(JSON.stringify({op:'peer',configuration:{iceServers:[],relayOnly:false,receiveMode:mode}})),'PeerTimeout')).id;
  let localVideo=null,phase=0,sent=0,retained=null,vp8Payloads=[];
  if(scenario!=='browserDecoded'){
    localVideo=(await br({op:'addVideo',width:WIDTH,height:HEIGHT,frameRate:25})).id;
    if(scenario==='nativeRtp'||scenario==='nativeRtpH264'){
      const transceiver=latestPeer.getTransceivers().find(value=>value.sender.track?.kind==='video');
      const mime=scenario==='nativeRtp'?'video/vp8':'video/h264';
      const codecs=RTCRtpSender.getCapabilities('video').codecs.filter(value=>value.mimeType.toLowerCase()===mime);
      check(transceiver&&codecs.length>0,'ChromeVp8Unavailable');transceiver.setCodecPreferences(codecs);
    }
  }
  stopped=false;failure=null;remoteVideo=null;ready=false;queues.native.length=queues.browser.length=0;
  pump=(async()=>{try{while(!stopped){for(const event of await rpc({op:'events'}))consume(event,true);for(let n=0;n<256;n++){const event=JSON.parse(runtime.poll(peer));if(!event)break;consume(event,false);}
    if(ready){while(queues.native.length)await br({op:'ice',candidate:queues.native.shift()});while(queues.browser.length)await nr({op:'ice',candidate:queues.browser.shift()});}
    await sleep(10);
  }}catch(error){failure=error;}})();
  if(scenario==='browserDecoded'){
    const offer=await nr({op:'offer'});const local=await nr({op:'localDescription',description:offer})||offer;
    await br({op:'remoteDescription',description:local});const answer=await br({op:'answer'});
    const remote=await br({op:'localDescription',description:answer})||answer;await nr({op:'remoteDescription',description:remote});
    check(payloads(answer.sdp,'h264').length>0,'BrowserDecodedH264');
  }else{
    const offer=await br({op:'offer'});const mime=scenario==='nativeRtpH264'?'h264':'vp8';vp8Payloads=payloads(offer.sdp,mime);
    const local=await br({op:'localDescription',description:offer})||offer;
    await nr({op:'remoteDescription',description:local});const answer=await nr({op:'answer'});
    if(scenario==='nativeDecoded')assertNativeH264(answer);else {vp8Payloads=payloads(answer.sdp,mime).filter(type=>vp8Payloads.includes(type));check(vp8Payloads.length>0,'NativeRtpCodec');}
    const remote=await nr({op:'localDescription',description:answer})||answer;await br({op:'remoteDescription',description:remote});
  }
  ready=true;
  await wait('ConnectionTimeout',async()=>{const a=await nr({op:'state'}),b=await br({op:'state'});return a.connection==='connected'&&b.connection==='connected';});
  producerRunning=true;
  if(localVideo)producer=(async()=>{try{while(producerRunning){const rgba=pattern('browser',phase),lease=runtime.reserve(peer,localVideo,rgba.length*2);check(lease,'InputBudget');try{runtime.writeVideo(peer,localVideo,rgba,WIDTH,HEIGHT);sent++;rgba.fill(0);}finally{runtime.release(lease);}await sleep(40);}}catch(error){failure=error;}})();
  for(phase=0;phase<2;phase++){
    await rpc({op:'phase',phase});
    if(scenario==='nativeRtp'||scenario==='nativeRtpH264'){
      await wait('NativeRtpTimeout',async()=>{const value=await rpc({op:'status'});return value.packets>5&&vp8Payloads.includes(value.payloadType)&&value.frames===0&&sent>5;});
      break;
    }
    if(scenario==='nativeDecoded')await wait('NativeDecodedTimeout',async()=>{const value=await rpc({op:'status'});return value.rgba&&value.frames>0&&sent>0;});
    else await wait('BrowserDecodedTimeout',()=>{
      if(!remoteVideo)return false;const frame=runtime.readVideo(peer,remoteVideo);if(!frame)return false;
      try{check(!frame.error,'BrowserFrameLimit');if(!pixels(frame,'native',phase))return false;if(!retained)retained=frame.rgba;return true;}finally{runtime.release(frame.lease);}
    });
  }
  if(retained)check(pixels({width:WIDTH,height:HEIGHT,rgba:retained},'native',0),'BrowserRetainedFrameMutated');
  producerRunning=false;if(producer)await bounded(producer,'ProducerJoin');producer=null;
  stopped=true;await bounded(pump,'PumpJoin');pump=null;
  await bounded(runtime.closePeer(peer),'PeerClose');await bounded(runtime.close(),'RuntimeClose');runtime=null;
  await rpc({op:'close',browserClosed:true,producerJoined:true});
}
// This independent real Chrome offer includes a codec the SDK decoded mode
// must exclude, alongside both supported video codecs. It does not alter SDP.
async function checkDecodedPreference(){
  const candidateRuntime=await openWebRtc(JSON.stringify(config.options)), offerer=new NativePC();
  let track, candidatePeer;
  try {
    const caps=JSON.parse(candidateRuntime.capabilities());
    check(caps.receiveModes.includes('decoded'),'BrowserDecodedCapabilityMissing');
    const canvas=document.createElement('canvas');canvas.width=WIDTH;canvas.height=HEIGHT;
    track=canvas.captureStream(25).getVideoTracks()[0];offerer.addTrack(track);
    const offer=await bounded(offerer.createOffer(),'PreferenceOffer');
    check(['vp8','h264','vp9'].every(codec=>payloads(offer.sdp,codec).length>0),'PreferenceOfferCodecsMissing');
    await bounded(offerer.setLocalDescription(offer),'PreferenceLocal');
    candidatePeer=reply(await bounded(candidateRuntime.request(JSON.stringify({op:'peer',configuration:{iceServers:[],relayOnly:false,receiveMode:'decoded'}})),'PreferencePeer')).id;
    const request=async value=>reply(await bounded(candidateRuntime.request(JSON.stringify({...value,peer:candidatePeer})),'PreferenceRequest'));
    await request({op:'remoteDescription',description:{type:offer.type,sdp:offer.sdp}});
    const answer=await request({op:'answer'});
    check(payloads(answer.sdp,'vp9').length===0,'PreferenceUnexpectedVp9');
    check(payloads(answer.sdp,'vp8').length>0&&payloads(answer.sdp,'h264').length>0,'PreferenceAllowedCodecsMissing');
  } finally {
    track?.stop();offerer.close();
    if(candidatePeer)await bounded(candidateRuntime.closePeer(candidatePeer),'PreferencePeerClose');
    await bounded(candidateRuntime.close(),'PreferenceRuntimeClose');
  }
}
let openWebRtc;
try{
  const bytes=await (await fetch('/nativekit/webrtc/nativekit-webrtc.mjs',{cache:'no-store'})).arrayBuffer();
  const hash=[...new Uint8Array(await crypto.subtle.digest('SHA-256',bytes))].map(v=>v.toString(16).padStart(2,'0')).join('');check(hash===config.moduleSha256,'ServedModuleShaMismatch');
  ({openWebRtc}=await import('/nativekit/webrtc/nativekit-webrtc.mjs'));
  const probe=await openWebRtc(JSON.stringify(config.options));
  try {
    const denied=JSON.parse(await probe.request(JSON.stringify({op:'peer',configuration:{iceServers:[],relayOnly:false,receiveMode:'rtp'}})));
    check(denied.ok===false&&denied.kind==='Unavailable','BrowserRtpMustFail');
  } finally {await probe.close();}
  await checkDecodedPreference();
  for(const scenario of ['nativeDecoded','nativeRtp','nativeRtpH264','browserDecoded'])await run(scenario);
  await rpc({op:'finish'});document.body.textContent='PASS: passive decoded and RTP receive';
}catch(error){
  producerRunning=false;stopped=true;try{if(producer)await bounded(producer,'Cleanup');}catch{}try{if(pump)await bounded(pump,'Cleanup');}catch{}try{if(runtime)await bounded(runtime.close(),'Cleanup');}catch{}
  try{await rpc({op:'fail',code:error?.gateCode||'PassiveFailure'});}catch{}
  document.body.textContent='FAIL: passive receive; details omitted';
}
