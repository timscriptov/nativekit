import assert from 'node:assert/strict';
import {VideoFrameColor} from '../../src/wasmJsMain/resources/nativekit/media/nativekit-video-color.mjs';

const profile={primaries:'bt709',transfer:'bt709',matrix:'bt709',fullRange:false};
const converter=new VideoFrameColor(profile);
function planes(format,values,depth=8){
    const bytes=depth===8?1:2,raw=new Uint8Array(512).fill(0xdd);
    const layout=values.map((value,p)=>{
        const offset=11+p*113,stride=17;
        const columns=p===0||p===3||format.startsWith('I444')?4:2;
        const rows=p===0||p===3||!format.startsWith('I420')&&format!=='NV12'?4:2;
        for(let y=0;y<rows;y++)for(let x=0;x<columns;x++){
            const at=offset+y*stride+x*bytes;
            raw[at]=value&255;if(bytes===2)raw[at+1]=value>>8;
        }
        return {offset,stride};
    });
    if(format==='NV12')for(let y=0;y<2;y++)for(let x=0;x<2;x++){
        const at=layout[1].offset+y*layout[1].stride+x*2;raw[at]=values[1];raw[at+1]=values[2];
    }
    return {format,visibleRect:{x:0,y:0,width:4,height:4},allocationSize:()=>raw.length,
        copyTo:async out=>{out.set(raw);return layout;}};
}
let cases=0;
for(const format of ['I420','I422','I444','NV12','I420A','I420P10','I422P12','I444P10']){
    const depth=format.endsWith('P10')?10:format.endsWith('P12')?12:8,scale=1<<(depth-8);
    const input=planes(format,[126*scale,128*scale,128*scale,117],depth);
    // The test buffer deliberately has offsets, padded rows and guard bytes.
    const result=await converter.read(input,8,8);
    assert.equal(result.length,8*8*4);
    for(let i=0;i<result.length;i+=4){assert.deepEqual(Array.from(result.slice(i,i+3)),[140,140,140]);assert.equal(result[i+3],format==='I420A'?117:255);}
    cases++;
}
for(const [y,expected]of [[16,0],[235,255]]){
    const result=await converter.read(planes('I420',[y,128,128]),8,8);
    assert.deepEqual(Array.from(result.slice(0,4)),[expected,expected,expected,255]);cases++;
}
const full=new VideoFrameColor({...profile,fullRange:true});
assert.deepEqual(Array.from((await full.read(planes('I420',[128,128,128]),8,8)).slice(0,4)),[140,140,140,255]);cases++;
for(const primaries of ['bt470bg','smpte170m','bt2020','smpte432']){
    const out=new Uint8Array(4);new VideoFrameColor({...profile,primaries}).rgb(0.5,0.5,0.5,out,0);
    assert.deepEqual(Array.from(out.slice(0,3)),[139,139,139]);cases++;
}
for(const format of ['RGBA','RGBX','BGRA','BGRX']){
    const raw=new Uint8Array(24).fill(0xdd);
    for(let y=0;y<2;y++)for(let x=0;x<2;x++)raw.set(format[0]==='B'?[129,87,33,41]:[33,87,129,41],y*12+x*4);
    const frame={format,visibleRect:{x:0,y:0,width:2,height:2},allocationSize:()=>raw.length,copyTo:async out=>{out.set(raw);return [{offset:0,stride:12}];}};
    const rgba=await new VideoFrameColor({...profile,transfer:'iec61966-2-1',matrix:'rgb'}).read(frame,2,2);
    for(let i=0;i<rgba.length;i+=4)assert.deepEqual(Array.from(rgba.slice(i,i+4)),[33,87,129,format.endsWith('A')?41:255]);cases++;
}
assert.throws(()=>VideoFrameColor.profile({colorSpace:{transfer:'pq'}},{height:1080}),e=>e.kind==='Unsupported');
await assert.rejects(converter.read({...planes('I420',[126,128,128]),allocationSize:()=>4096},8,8),e=>e.kind==='Limit');
await assert.rejects(converter.read({...planes('I420',[126,128,128]),copyTo:async()=>[{offset:600,stride:4}]},8,8),e=>e.kind==='Decode');
console.log(`MEDIA_VIDEO_COLOR_DONE cases=${cases} range=limited/full layouts=12 stride=padded depth=8/10/12`);
