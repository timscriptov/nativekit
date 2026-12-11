// Independent fixture oracles. No SDK internals, codec substitutions or SDP editing.
export const RATE=48000, WIDTH=64, HEIGHT=48, WINDOW=24000;
export const TONES={native:[440,554],browser:[660,880]};
const colors={native:[[[220,20,20],[20,20,220]],[[20,220,20],[220,20,20]]],browser:[[[20,220,20],[220,220,20]],[[20,20,220],[20,220,220]]]};
export function check(value,code){if(!value)throw Object.assign(new Error(code),{gateCode:code});}
export function pattern(side,phase){const rgba=new Uint8Array(WIDTH*HEIGHT*4);for(let y=0;y<HEIGHT;y++)for(let x=0;x<WIDTH;x++){const at=(y*WIDTH+x)*4;rgba.set(colors[side][phase][x<32?0:1],at);rgba[at+3]=255;}return rgba;}
export function pixels(frame,side,phase){
  check(frame.width===WIDTH&&frame.height===HEIGHT&&frame.rgba.length===WIDTH*HEIGHT*4,'DecodedDimensions');
  for(const [half,x] of [[0,16],[1,48]]){const sums=[0,0,0,0];for(let y=20;y<28;y++)for(let px=x-4;px<x+4;px++)for(let c=0;c<4;c++)sums[c]+=frame.rgba[(y*WIDTH+px)*4+c];if(sums[3]/64<200)return false;for(let c=0;c<3;c++)if(Math.abs(sums[c]/64-colors[side][phase][half][c])>40)return false;}return true;
}
const median=values=>{const sorted=[...values].sort((a,b)=>a-b);return sorted.length%2?sorted[(sorted.length-1)/2]:(sorted[sorted.length/2-1]+sorted[sorted.length/2])/2;};
export class AudioWindow{
  constructor(){this.samples=[];this.total=0;this.blocks=0;this.timestamp=-1;}
  add(block){check(block.channels===1||block.channels===2,'DecodedChannels');check(block.sampleRate===RATE,'DecodedRate');check(block.samples.length>0&&block.samples.length%block.channels===0,'DecodedPcmLayout');const stamp=Number(block.timestampNanos);check(Number.isFinite(stamp)&&stamp>=this.timestamp,'PcmClock');this.timestamp=stamp;check(Number(block.droppedFrames)>=0,'PcmDropCount');for(let i=0;i<block.samples.length;i+=block.channels){let mono=0;for(let c=0;c<block.channels;c++){const v=block.samples[i+c];check(Number.isFinite(v)&&Math.abs(v)<=1.001,'DecodedPcmValue');mono+=v/block.channels;}this.samples.push(mono);this.total++;}if(this.samples.length>WINDOW)this.samples.splice(0,this.samples.length-WINDOW);this.blocks++;}
  measure(expected){
    if(this.samples.length<WINDOW)return null;
    const data=this.samples.slice(Math.floor(WINDOW*.2),Math.floor(WINDOW*.8));const rms=Math.sqrt(data.reduce((s,v)=>s+v*v,0)/data.length);if(rms<.02)return null;
    const threshold=Math.max(.01,rms*.1),crossings=[];let armed=false;
    for(let i=1;i<data.length;i++){if(data[i]<=-threshold)armed=true;if(armed&&data[i-1]<0&&data[i]>=0){crossings.push(i-1-data[i-1]/(data[i]-data[i-1]));armed=false;}}
    if(crossings.length<50)return null;
    const periods=crossings.slice(1).map((v,i)=>v-crossings[i]),middle=median(periods),deviation=median(periods.map(v=>Math.abs(v-middle)))/middle;
    if(periods.filter(v=>Math.abs(v-middle)<=middle*.05).length<periods.length*.95||deviation>.02)return null;
    const frequencyHz=RATE/middle;if(Math.abs(frequencyHz-expected)>3)return null;
    return {frequencyHz,rms,samples:this.total,pcmBlocks:this.blocks};
  }
}
