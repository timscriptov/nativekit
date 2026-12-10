// Test-only counters: no SDP, ICE candidates, credentials, IDs or device data.
(() => {
  const counts = {tracksAudio:0,tracksVideo:0,polledAudio:0,polledVideo:0,unmutedAudio:0,unmutedVideo:0,audioCallbacks:0,audioNonSilent:0,videoFrames:0,phase0Frames:0,phase1Frames:0};
  const stringify=JSON.stringify;
  JSON.stringify=function(value,...args) {
    if(value?.type==='track' && value.local===false && (value.kind==='audio'||value.kind==='video'))
      counts[value.kind==='audio'?'polledAudio':'polledVideo']++;
    return stringify.call(this,value,...args);
  };
  const peers = new Set();
  const NativePeer = globalThis.RTCPeerConnection;
  globalThis.RTCPeerConnection = class extends NativePeer {
    constructor(...args) {
      super(...args);peers.add(this);
      this.addEventListener('track', event => {
        const track=event.track, audio=track.kind==='audio';
        counts[audio?'tracksAudio':'tracksVideo']++;
        track.addEventListener('unmute',()=>counts[audio?'unmutedAudio':'unmutedVideo']++);
      });
      this.addEventListener('connectionstatechange',()=>{if(this.connectionState==='closed')peers.delete(this);});
    }
  };
  const context=globalThis.AudioContext?.prototype;
  if(context?.createScriptProcessor) {
    const create=context.createScriptProcessor;
    context.createScriptProcessor=function(...args) {
      const node=create.apply(this,args);
      node.addEventListener('audioprocess',event=>{
        counts.audioCallbacks++;
        const samples=event.inputBuffer.getChannelData(0);
        let energy=0;for(const value of samples)energy+=value*value;
        if(Math.sqrt(energy/samples.length)>0.02)counts.audioNonSilent++;
      });
      return node;
    };
  }
  const draw=CanvasRenderingContext2D.prototype.drawImage;
  CanvasRenderingContext2D.prototype.drawImage=function(source,...args) {
    if(source instanceof HTMLVideoElement && source.readyState>=2)counts.videoFrames++;
    return draw.call(this,source,...args);
  };
  const pixels=CanvasRenderingContext2D.prototype.getImageData;
  CanvasRenderingContext2D.prototype.getImageData=function(...args) {
    const result=pixels.apply(this,args);
    if(result.width===64 && result.height===48) {
      const sample=x=>{const i=(24*64+x)*4;return [result.data[i],result.data[i+1],result.data[i+2]];};
      const left=sample(16),right=sample(48),dominant=(values,c)=>values[c]>=values[(c+1)%3]+70 && values[c]>=values[(c+2)%3]+70;
      if(dominant(left,0)&&dominant(right,2))counts.phase0Frames++;
      if(dominant(left,1)&&dominant(right,0))counts.phase1Frames++;
    }
    return result;
  };
  setInterval(async()=>{
    const media={outAudio:0,outVideo:0,inAudio:0,inVideo:0,decodedVideo:0};
    for(const peer of peers) try {
      const report=await peer.getStats();
      report.forEach(entry=>{
        const kind=entry.kind||entry.mediaType;
        if(entry.type==='outbound-rtp' && kind==='audio')media.outAudio+=entry.packetsSent||0;
        if(entry.type==='outbound-rtp' && kind==='video')media.outVideo+=entry.packetsSent||0;
        if(entry.type==='inbound-rtp' && kind==='audio')media.inAudio+=entry.packetsReceived||0;
        if(entry.type==='inbound-rtp' && kind==='video'){media.inVideo+=entry.packetsReceived||0;media.decodedVideo+=entry.framesDecoded||0;}
      });
    } catch (_) {}
    console.info('NativeKit WebRTC gate counters',JSON.stringify({...counts,...media}));
  },5000);
})();
