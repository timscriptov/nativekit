import assert from 'node:assert/strict';
import {mkdirSync,readdirSync,readFileSync,writeFileSync,unlinkSync} from 'node:fs';
import {join,resolve} from 'node:path';
import {spawnSync} from 'node:child_process';
import {createHash} from 'node:crypto';
import {devNull} from 'node:os';

const directory=process.argv[2];assert(directory,'usage: node fixtures-video.mjs empty-output-directory (FFmpeg/FFprobe required)');
const root=resolve(directory);mkdirSync(root,{recursive:true});assert.equal(readdirSync(root).length,0,'Use an empty output directory');
function command(tool,args){const result=spawnSync(tool,args,{encoding:'utf8',maxBuffer:16*1024*1024});assert.equal(result.status,0,result.error?.message??result.stderr);return result.stdout;}
// An independent ISO BMFF timing oracle. FFprobe 8.x delays signed-CTS fragments
// (FFmpeg PR #25929); retain its output, but derive timestamps from the boxes.
function boxes(data,start=0,end=data.length) {
    const result=[];
    while(start<end) {
        assert(start+8<=end);let size=data.readUInt32BE(start),header=8;
        if(size===1){assert(start+16<=end);size=Number(data.readBigUInt64BE(start+8));header=16;}
        if(size===0)size=end-start;
        assert(size>=header&&start+size<=end);
        result.push({type:data.toString('ascii',start+4,start+8),start: start+header,end:start+size});start+=size;
    }
    return result;
}
function mp4Timeline(data,trackId) {
    const top=boxes(data),moov=top.find(b=>b.type==='moov');assert(moov);
    const children=b=>boxes(data,b.start,b.end),find=(b,type)=>{const v=children(b).find(c=>c.type===type);assert(v,type);return v;};
    const track=children(moov).filter(b=>b.type==='trak').find(b=>{const h=find(b,'tkhd'),v=data[h.start];return data.readUInt32BE(h.start+(v?20:12))===trackId;});assert(track);
    const stbl=find(find(find(track,'mdia'),'minf'),'stbl');
    const optional=(b,type)=>children(b).find(c=>c.type===type);
    const expand=b=>{const out=[];for(let i=0,n=data.readUInt32BE(b.start+4);i<n;i++){const at=b.start+8+i*8;const count=data.readUInt32BE(at);const value=b.type==='ctts'&&data[b.start]===1?data.readInt32BE(at+4):data.readUInt32BE(at+4);for(let j=0;j<count;j++)out.push(value);}return out;};
    const durations=expand(find(stbl,'stts')),ctts=optional(stbl,'ctts'),offsets=ctts?expand(ctts):durations.map(()=>0);
    assert.equal(durations.length,offsets.length);
    const sync=optional(stbl,'stss'),keys=sync?new Set(Array.from({length:data.readUInt32BE(sync.start+4)},(_,i)=>data.readUInt32BE(sync.start+8+i*4)-1)):null;
    const result=[];let dts=0;
    durations.forEach((duration,i)=>{result.push({dts,pts:dts+offsets[i],duration,key:keys===null||keys.has(i)});dts+=duration;});
    const mvex=optional(moov,'mvex'),trex=mvex&&children(mvex).find(b=>b.type==='trex'&&data.readUInt32BE(b.start+4)===trackId);
    for(const moof of top.filter(b=>b.type==='moof'))for(const traf of children(moof).filter(b=>b.type==='traf')) {
        const tfhd=find(traf,'tfhd');if(data.readUInt32BE(tfhd.start+4)!==trackId)continue;
        assert(trex);const flags=data.readUIntBE(tfhd.start+1,3);let at=tfhd.start+8;
        if(flags&1)at+=8;if(flags&2)at+=4;
        const defaultDuration=flags&8?data.readUInt32BE(at):data.readUInt32BE(trex.start+12);if(flags&8)at+=4;
        if(flags&16)at+=4;const defaultFlags=flags&32?data.readUInt32BE(at):data.readUInt32BE(trex.start+20);
        const tfdt=optional(traf,'tfdt');if(tfdt)dts=data[tfdt.start]===1?Number(data.readBigUInt64BE(tfdt.start+4)):data.readUInt32BE(tfdt.start+4);
        for(const run of children(traf).filter(b=>b.type==='trun')) {
            const bits=data.readUIntBE(run.start+1,3),count=data.readUInt32BE(run.start+4);let cursor=run.start+8;
            if(bits&1)cursor+=4;const first=bits&4?data.readUInt32BE(cursor):null;if(bits&4)cursor+=4;
            for(let i=0;i<count;i++) {
                const duration=bits&256?data.readUInt32BE(cursor):defaultDuration;if(bits&256)cursor+=4;
                if(bits&512)cursor+=4;
                const sampleFlags=bits&1024?data.readUInt32BE(cursor):(i===0&&first!==null?first:defaultFlags);if(bits&1024)cursor+=4;
                const offset=bits&2048?(data[run.start]===1?data.readInt32BE(cursor):data.readUInt32BE(cursor)):0;if(bits&2048)cursor+=4;
                result.push({dts,pts:dts+offset,duration,key:(sampleFlags&65536)===0});dts+=duration;
            }
            assert.equal(cursor,run.end);
        }
    }
    return result;
}
const cases=[
    ['bframes.mp4','libx264',[]],
    ['fractional.mp4','libx264',[]],
    ['portrait.mp4','libx264',[]],
    ['gray.mp4','libx264',[]],
    ['signed-offsets.mp4','libx264',['-movflags','+negative_cts_offsets']],
    ['fragments.mp4','libx264',['-movflags','frag_keyframe+empty_moov+default_base_moof']],
    ['signed-fragments.mp4','libx264',['-movflags','frag_keyframe+empty_moov+default_base_moof+negative_cts_offsets']],
    ['delayed-fragments.mp4','libx264',['-movflags','frag_keyframe+empty_moov+default_base_moof','-output_ts_offset','2']],
    ['av.mp4','libx264',[]],
    ['av-fragments.mp4','libx264',['-movflags','frag_keyframe+empty_moov+default_base_moof+negative_cts_offsets']],
    ['av-reordered-defaults.mp4','libx264',['-movflags','frag_keyframe+empty_moov+default_base_moof']],
    ['vp8.webm','libvpx',[]],['vp9.webm','libvpx-vp9',[]],['bframes.mkv','libx264',[]],
];
for(const [name,codec,options] of cases) {
    const path=join(root,name),h264=codec==='libx264';
    const av=name.startsWith('av');
    const source=name==='gray.mp4'?'color=c=gray:size=32x32:rate=25:duration=0.2,geq=lum=126:cb=128:cr=128,setparams=range=limited:color_primaries=bt709:color_trc=bt709:colorspace=bt709':name==='portrait.mp4'?'color=c=red:size=1080x1920:rate=25:duration=0.2':name==='fractional.mp4'?'testsrc2=size=160x96:rate=30000/1001:duration=1.001':'testsrc2=size=160x96:rate=25:duration=1.2';
    const args=['-y','-v','error','-filter_threads','1','-f','lavfi','-i',source];
    // Explicit matrix conversion and VUI tagging make red an independent RGBA oracle.
    if(name==='portrait.mp4')args.push('-vf','scale=in_color_matrix=bt601:out_color_matrix=bt709','-colorspace','bt709','-color_trc','bt709','-color_primaries','bt709');
    if(name==='gray.mp4')args.push('-qp','1','-colorspace','bt709','-color_trc','bt709','-color_primaries','bt709','-color_range','tv');
    if(av)args.push('-f','lavfi','-i','sine=frequency=997:sample_rate=48000:duration=1.2','-map','0:v:0','-map','1:a:0','-c:a','aac','-ac','1');
    else args.push('-an');
    args.push('-c:v',codec,'-threads','1','-g','12','-pix_fmt','yuv420p');
    const colorTagged=['portrait.mp4','gray.mp4'].includes(name);
    args.push(...(h264?['-preset',name==='gray.mp4'?'medium':'veryfast','-bf','3','-x264-params',colorTagged?'scenecut=0:colorprim=bt709:transfer=bt709:colormatrix=bt709:fullrange=off':'scenecut=0']:['-deadline','realtime','-cpu-used','8','-b:v','200k']));
    if(name.endsWith('.mp4'))args.push('-use_editlist','0');
    command('ffmpeg',[...args,...options,path]);
    if(name==='av-reordered-defaults.mp4') {
        const data=readFileSync(path),moov=boxes(data).find(b=>b.type==='moov');
        const mvex=boxes(data,moov.start,moov.end).find(b=>b.type==='mvex');
        const defaults=boxes(data,mvex.start,mvex.end).filter(b=>b.type==='trex');
        assert.equal(defaults.length,2);const [a,b]=defaults;assert.equal(a.end-a.start,b.end-b.start);
        const one=Buffer.from(data.subarray(a.start-8,a.end)),two=Buffer.from(data.subarray(b.start-8,b.end));
        two.copy(data,a.start-8);one.copy(data,b.start-8);writeFileSync(path,data);
    }
    if(name==='delayed-fragments.mp4') {
        // Force a real nonzero fragment epoch; some muxer versions normalize
        // output_ts_offset when empty_moov is enabled.
        const data=readFileSync(path);let at=0,changed=0;
        while((at=data.indexOf(Buffer.from('tfdt'),at))>=0) {
            const size=data.readUInt32BE(at-4),version=data[at+4];assert(size===(version===1?20:16));
            if(version===1)data.writeBigUInt64BE(data.readBigUInt64BE(at+8)+25600n,at+8);
            else data.writeUInt32BE(data.readUInt32BE(at+8)+25600,at+8);
            changed++;at+=size-4;
        }
        assert(changed>=3);writeFileSync(path,data);
    }
    const reference=JSON.parse(command('ffprobe',['-v','error','-select_streams','v:0','-show_streams','-show_packets','-show_data','-of','json',path]));
    assert.equal(reference.streams.length,1);
    if(colorTagged){
        assert.equal(reference.streams[0].color_space,'bt709');assert.equal(reference.streams[0].color_transfer,'bt709');assert.equal(reference.streams[0].color_primaries,'bt709');assert.equal(reference.streams[0].color_range,'tv');
    }
    if(name==='gray.mp4'){
        const decoded=spawnSync('ffmpeg',['-v','error','-threads','1','-i',path,'-frames:v','1','-threads','1','-pix_fmt','yuv420p','-f','rawvideo','pipe:1'],{maxBuffer:4096});
        assert.equal(decoded.status,0);assert.equal(decoded.stdout.length,1536);
        assert(decoded.stdout.subarray(0,1024).every(v=>v===126));assert(decoded.stdout.subarray(1024).every(v=>v===128),'Known color planes must survive encoding');
        reference.colorOracle={y:126,cb:128,cr:128,range:'limited',transfer:'bt709',srgb:140,tolerance:2};
    }
    reference.packets=reference.packets.map(packet=>{
        const hex=packet.data.split('\n').filter(line=>/^[0-9a-f]{8}:/.test(line)).map(line=>line.slice(10).split('  ')[0].replace(/\s/g,'')).join('');
        assert.equal(hex.length,Number(packet.size)*2);
        return {pts:packet.pts,dts:packet.dts,duration:packet.duration,key:packet.flags.includes('K'),hex};
    });
    assert.equal(reference.packets.length,['portrait.mp4','gray.mp4'].includes(name)?5:30);
    if(name.endsWith('.mp4')) {
        const timing=mp4Timeline(readFileSync(path),Number(reference.streams[0].id));assert.equal(timing.length,reference.packets.length);
        reference.ffprobePackets=reference.packets.map(({hex,...packet})=>packet);
        const shifts=new Set();
        reference.packets.forEach((packet,i)=>{
            assert.equal(packet.key,timing[i].key);assert.equal(packet.duration,timing[i].duration);
            shifts.add(packet.pts-timing[i].pts);Object.assign(packet,timing[i]);
        });
        assert.equal(shifts.size,1,'FFprobe PTS shift must be constant, never hide varying errors');
        const shift=[...shifts][0];
        const reorder=Math.max(0,...timing.map(p=>p.dts-p.pts));
        assert(shift===0||(['signed-fragments.mp4','av-fragments.mp4'].includes(name)&&shift===reorder),'Unexpected FFprobe timestamp discrepancy');
        reference.timestampOracle='ISO BMFF stts/ctts/tfdt/trun; raw DTS without decoder-specific normalization';
        reference.ffprobePtsShift=shift;
    }
    if(av) {
        const audio=JSON.parse(command('ffprobe',['-v','error','-select_streams','a:0','-show_streams','-show_packets','-show_data','-of','json',path]));
        assert.equal(audio.streams.length,1);
        const timeline=mp4Timeline(readFileSync(path),Number(audio.streams[0].id));assert.equal(timeline.length,audio.packets.length);
        reference.audio={stream:audio.streams[0],packets:audio.packets.map((packet,i)=>{
            const hex=packet.data.split('\n').filter(line=>/^[0-9a-f]{8}:/.test(line)).map(line=>line.slice(10).split('  ')[0].replace(/\s/g,'')).join('');
            assert.equal(hex.length,Number(packet.size)*2);assert.equal(packet.pts,timeline[i].pts);
            return {...timeline[i],hex};
        })};
    }
    reference.sourceSha256=createHash('sha256').update(readFileSync(path)).digest('hex');
    writeFileSync(path+'.json',JSON.stringify(reference,null,2)+'\n');
    console.log(`MEDIA_VIDEO_FIXTURE_DONE file=${name} packets=${reference.packets.length}`);
}
// Two-pass VP9 exercises frame-threaded/alt-ref batches beyond short GOP fixtures.
{
    const path=join(root,'vp9-hidden.webm'),log=join(root,'.vp9-pass');
    const args=['-v','error','-y','-f','lavfi','-i','testsrc2=size=160x96:rate=30:duration=40','-an','-c:v','libvpx-vp9','-threads','1','-b:v','256k','-lag-in-frames','25','-auto-alt-ref','1','-g','240','-cpu-used','4','-passlogfile',log];
    command('ffmpeg',[...args,'-pass','1','-f','null',devNull]);
    command('ffmpeg',[...args,'-pass','2',path]);
    for(const name of readdirSync(root))if(name.startsWith('.vp9-pass'))unlinkSync(join(root,name));
    const reference=JSON.parse(command('ffprobe',['-v','error','-select_streams','v:0','-show_frames','-show_streams','-of','json',path]));
    assert.equal(reference.frames.length,1200);reference.sourceSha256=createHash('sha256').update(readFileSync(path)).digest('hex');
    writeFileSync(path+'.json',JSON.stringify(reference,null,2)+'\n');
    console.log('MEDIA_VIDEO_LONG_FIXTURE_DONE frames=1200');
}
