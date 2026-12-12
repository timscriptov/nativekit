import assert from 'node:assert/strict';
import {mkdirSync,readdirSync,readFileSync,writeFileSync} from 'node:fs';
import {resolve,join} from 'node:path';
import {spawnSync} from 'node:child_process';
import {createHash} from 'node:crypto';
import {fileURLToPath} from 'node:url';

const directory=process.argv[2];
assert(directory,'usage: node fixtures-opus.mjs empty-output-directory (requires FFmpeg with libopus)');
const root=resolve(directory), path=name=>join(root,name);
mkdirSync(root,{recursive:true});assert.equal(readdirSync(root).length,0,'Use an empty fixture directory');
function ffmpeg(...args) {
    const result=spawnSync('ffmpeg',['-y','-v','error','-filter_threads','1','-threads','1',...args],{encoding:'utf8'});
    assert.equal(result.status,0,result.error?.message??result.stderr);
}
const frames=113808, channels=new Map();
const source='aevalsrc=0.15*sin(2*PI*440*t)+0.05*sin(2*PI*15000*t)|0.1*sin(2*PI*713*t)+0.06*sin(2*PI*2700*t):s=48000:d=2.371';
ffmpeg('-f','lavfi','-i',source,'-c:a','pcm_s16le',path('source.wav'));
ffmpeg('-i',path('source.wav'),'-c:a','libopus','-application','lowdelay','-b:a','96000','-frame_duration','20',path('celt.opus'));
channels.set('celt.opus',2);
for(const extension of ['webm','mp4']) {
    ffmpeg('-i',path('celt.opus'),'-c:a','copy',path('celt.'+extension));channels.set('celt.'+extension,2);
}
ffmpeg('-i',path('celt.opus'),'-c:a','copy','-live','1',path('live.webm'));channels.set('live.webm',2);
for(const [name,bitrate,cutoff] of [['silk',10000,8000],['hybrid',24000,12000]]) {
    ffmpeg('-i',path('source.wav'),'-ac','1','-c:a','libopus','-application','voip','-b:a',String(bitrate),'-cutoff',String(cutoff),'-frame_duration','20',path(name+'.opus'));
    channels.set(name+'.opus',1);
}
for(const [count,layout] of [[3,'3.0'],[4,'quad'],[5,'5.0'],[6,'5.1'],[7,'6.1'],[8,'7.1']]) {
    const name=count===6?'surround.opus':`channels-${count}.opus`;
    const expression=Array.from({length:count},(_,c)=>`0.1*sin(2*PI*${317+179*c}*t)`).join('|');
    ffmpeg('-f','lavfi','-i',`aevalsrc=${expression}:s=48000:d=2.371:c=${layout}`,'-c:a','libopus','-application','audio','-mapping_family','1','-b:a',String(64000*count),path(name));
    channels.set(name,count);
}
// Change only header gain, retaining identical compressed audio packets.
const gain=readFileSync(path('celt.opus')),firstPayload=27+gain[26];
assert.equal(gain.subarray(firstPayload,firstPayload+8).toString(),'OpusHead');gain.writeInt16LE(6*256,firstPayload+16);
const pageSize=firstPayload+gain.subarray(27,firstPayload).reduce((a,b)=>a+b,0);gain.writeUInt32LE(0,22);let crc=0;
for(const byte of gain.subarray(0,pageSize)) {
    crc^=byte<<24;for(let i=0;i<8;i++)crc=((crc<<1)^((crc&0x80000000)?0x04c11db7:0))>>>0;
}
gain.writeUInt32LE(crc,22);writeFileSync(path('gain.opus'),gain);channels.set('gain.opus',2);
const mp4=readFileSync(path('celt.mp4')),dops=mp4.indexOf(Buffer.from('dOps'));assert(dops>=0);
mp4.writeInt16BE(6*256,dops+4+8);writeFileSync(path('gain.mp4'),mp4);channels.set('gain.mp4',2);

function ogg(data) {
    let at=0,partial=[],granule=0n;const packets=[];
    while(at<data.length) {
        assert.equal(data.subarray(at,at+4).toString(),'OggS');granule=data.readBigUInt64LE(at+6);
        const sizes=data.subarray(at+27,at+27+data[at+26]);let cursor=at+27+sizes.length;
        for(const size of sizes) {
            partial.push(data.subarray(cursor,cursor+size));cursor+=size;
            if(size<255){packets.push(Buffer.concat(partial));partial=[];}
        }
        at=cursor;
    }
    assert.equal(partial.length,0);return {packets,granule:Number(granule)};
}
function bytes(value,length) {const result=Buffer.alloc(length);for(let i=length-1;i>=0;i--){result[i]=Number(value&255n);value>>=8n;}return result;}
function vint(number) {const value=BigInt(number);for(let n=1;n<=8;n++)if(value<(1n<<BigInt(7*n))-1n)return bytes((1n<<BigInt(7*n))|value,n);throw Error('vint overflow');}
const element=(id,data)=>Buffer.concat([Buffer.from(id,'hex'),vint(data.length),data]);
const uint=(id,value)=>element(id,bytes(BigInt(value),Math.max(1,Math.ceil(BigInt(value).toString(2).length/8))));
const concat=(...values)=>Buffer.concat(values), unknown=Buffer.from('01ffffffffffffff','hex');
ffmpeg('-i',path('source.wav'),'-c:a','libopus','-application','lowdelay','-b:a','96000','-vbr','off','-frame_duration','2.5',path('lacing-source.opus'));
const encoded=ogg(readFileSync(path('lacing-source.opus'))),head=encoded.packets[0],packets=encoded.packets.slice(2);
assert.equal(new Set(packets.map(p=>p.length)).size,1);const delay=head.readUInt16LE(10),padding=packets.length*120-encoded.granule;
assert.equal(encoded.granule-delay,frames);assert(padding>=0&&padding<120);
const header=element('1a45dfa3',concat(uint('4286',1),uint('42f7',1),uint('42f2',4),uint('42f3',8),element('4282',Buffer.from('webm')),uint('4287',4),uint('4285',2)));
const info=element('1549a966',concat(uint('2ad7b1',1000000),element('4d80',Buffer.from('NativeKit conformance')),element('5741',Buffer.from('NativeKit conformance'))));
const rate=Buffer.alloc(8);rate.writeDoubleBE(48000);
const tracks=element('1654ae6b',element('ae',concat(uint('d7',1),uint('73c5',1),uint('83',2),element('86',Buffer.from('A_OPUS')),element('63a2',head),uint('56aa',delay*1000000000/48000),uint('56bb',80000000),element('e1',concat(element('b5',rate),uint('9f',2))))));
for(const [name,bits] of [['xiph',2],['fixed',4],['ebml',6]]) {
    const groups=[];for(let at=0;at<packets.length-1;at+=7)groups.push([at,packets.slice(at,Math.min(at+7,packets.length-1))]);
    // Keep final padding in a separate packet: FFmpeg applies BlockGroup padding
    // to each laced packet, so it cannot independently verify padding on a lace.
    groups.push([packets.length-1,packets.slice(-1)]);const blocks=[];
    for(const [at,group] of groups) {
        const mode=group.length>1?bits:0,stamp=Buffer.alloc(2);stamp.writeInt16BE(Math.floor((at*120*1000+24000)/48000));
        const lace=[];if(mode) {
            lace.push(Buffer.from([group.length-1]));
            if(name==='xiph')for(const packet of group.slice(0,-1))lace.push(Buffer.from([...Array(Math.floor(packet.length/255)).fill(255),packet.length%255]));
            if(name==='ebml')lace.push(vint(group[0].length),Buffer.alloc(group.length-2,0xbf));
        }
        const last=at+group.length===packets.length,block=concat(Buffer.from([0x81]),stamp,Buffer.from([mode|(last?0:128)]),...lace,...group);
        blocks.push(last&&padding?element('a0',concat(element('a1',block),element('75a2',bytes(BigInt(padding*1000000000/48000),8)))):element('a3',block));
    }
    const filename=`laced-${name}.webm`;
    writeFileSync(path(filename),concat(header,Buffer.from('18538067','hex'),unknown,info,tracks,Buffer.from('1f43b675','hex'),unknown,uint('e7',0),...blocks));channels.set(filename,2);
}
const modes={};
for(const name of ['celt','silk','hybrid'])modes[name]=[...new Set(ogg(readFileSync(path(name+'.opus'))).packets.slice(2).map(p=>p[0]>>3))].sort((a,b)=>a-b);
// A Hybrid stream can legitimately switch to CELT between packets.
assert(modes.celt.every(n=>n>=16)&&modes.silk.every(n=>n<12)&&modes.hybrid.some(n=>n>=12&&n<16),JSON.stringify(modes));
for(const [name,count] of channels) {
    const trim=name.endsWith('.mp4')?['-af',`atrim=end_sample=${frames}`]:[];
    ffmpeg('-c:a','libopus','-i',path(name),...trim,'-c:a','pcm_f32le','-f','f32le',path(name+'.f32'));
    assert.equal(readFileSync(path(name+'.f32')).length,frames*count*4,name);
}
const transient = 'chrome-opus-transient.webm';
writeFileSync(path(transient), readFileSync(new URL(transient, import.meta.url)));
ffmpeg('-request_sample_fmt','flt','-c:a','libopus','-i',path(transient),'-c:a','pcm_f32le','-f','f32le',path(transient+'.f32'));
assert.equal(readFileSync(path(transient+'.f32')).length,43200*4);
const clip = spawnSync('python3', [fileURLToPath(new URL('opus-soft-clip-reference.py', import.meta.url)),
    path(transient+'.f32')], {encoding:'utf8'});
assert.equal(clip.status,0,clip.error?.message??clip.stderr);
// Keep every compressed packet but introduce a 10 ms gap after the first packet.
const gap = 'chrome-opus-gap.webm';
ffmpeg('-i',path(transient),'-c:a','copy','-bsf:a','setts=pts=PTS+10*gte(N\\,1):dts=DTS+10*gte(N\\,1)',path(gap));
const files=Object.fromEntries(readdirSync(root).map(name=>{const data=readFileSync(path(name));return [name,{bytes:data.length,sha256:createHash('sha256').update(data).digest('hex')}];}));
writeFileSync(path('manifest.json'),JSON.stringify({frames,sampleRate:48000,fixtures:channels.size+1,timelineFixtures:[gap],opusConfigurations:modes,files},null,2)+'\n');
console.log(`MEDIA_OPUS_FIXTURES_DONE formats=${channels.size+1} frames=${frames} directory=${root}`);
