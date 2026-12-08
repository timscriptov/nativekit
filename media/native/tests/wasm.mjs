import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {join} from 'node:path';
const [enginePath, fixtureDirectory] = process.argv.slice(2);
assert(enginePath && fixtureDirectory, 'usage: wasm.mjs engine.wasm fixture-directory');
const sources = new Map(); let instance, nextId = 1, requests = 0, bytesRead = 0;
({instance} = await WebAssembly.instantiate(readFileSync(enginePath), {nativekit_media_host: {
    read_at(id, position, pointer, length) {
        const source = sources.get(id); if (!source || length > 65536) return -1;
        const start = Number(position); if (!Number.isSafeInteger(start) || start < 0 || start > source.size) return -1;
        const count = Math.min(length, 17, source.size-start);
        const output = new Uint8Array(instance.exports.memory.buffer, pointer, count); output.fill(0);
        if (start < source.data.length) output.set(source.data.subarray(start, Math.min(start+count, source.data.length)));
        requests++; bytesRead += count; return count;
    }
}}));
const api = instance.exports; assert.equal(api.nk_media_abi_version(), 1);
const workspace = api.nk_media_wasm_buffer(65536*8*4+8256); assert(workspace);
const handleAt = workspace, readAt = workspace+16, jsonAt = workspace+64, pcmAt = workspace+8192;
function view() { return new DataView(api.memory.buffer); }
function textAt(pointer, size) { return new TextDecoder().decode(new Uint8Array(api.memory.buffer, pointer, Number(size))); }
function error() { const n = api.nk_media_error_copy_json(jsonAt, 4096n); assert(n > 0n && n < 4096n); return textAt(jsonAt,n); }
function check(status) { assert.equal(status, 0n, status === 0n ? '' : error()); }
function open(name, virtualSize) {
    const data = readFileSync(join(fixtureDirectory,name)), id = nextId++, size = virtualSize ?? data.length;
    sources.set(id, {data,size}); check(api.nk_media_wasm_open(id, BigInt(size), 0, 0, handleAt));
    const handle = view().getBigUint64(handleAt,true); assert(handle);
    const n = api.nk_media_decoder_info_json(handle,jsonAt,4096n); assert(n > 0n && n < 4096n);
    return {handle,id,info:JSON.parse(textAt(jsonAt,n))};
}
function read(handle) {
    check(api.nk_media_decoder_read(handle,pcmAt,257n,readAt)); const data = view();
    const frames = Number(data.getBigUint64(readAt,true)), position = Number(data.getBigUint64(readAt+8,true));
    const end = data.getBigUint64(readAt+24,true); assert(frames <= 257 && end <= 1n);
    return {position,end:end===1n,pcm:Array.from(new Float32Array(api.memory.buffer,pcmAt,frames))};
}
for (const name of ['base.wav','flac.flac','mp3.mp3','aac.m4a','alac.m4a','vorbis.ogg','aiff.aiff','caf.caf','webm.webm','mp2.mp2']) {
    const {handle,id,info} = open(name); assert.equal(info.sample_rate,48000); assert.equal(info.channels,1);
    let position = info.first_frame; const pcm=[];
    while (true) { const result=read(handle); assert.equal(result.position,position,name); if(result.end) break;
        assert(result.pcm.length); assert(result.pcm.every(x=>Number.isFinite(x)&&Math.abs(x)<=1));
        pcm.push(...result.pcm); position+=result.pcm.length;
    }
    assert(pcm.length>=18000&&pcm.length<22000,name); assert(pcm.some(x=>Math.abs(x)>.01),name);
    for (const index of [0,17,5000,15007,pcm.length-1]) {
        const target=info.first_frame+index; check(api.nk_media_decoder_seek(handle,BigInt(target),handleAt));
        assert.equal(Number(view().getBigUint64(handleAt,true)),target,name); const result=read(handle);
        assert.equal(result.position,target,name); assert(result.pcm.length,name);
        const radius=info.position_accuracy_frames===1?0:info.position_accuracy_frames;
        let difference=Infinity;
        for(let start=Math.max(0,index-radius);start<=Math.min(pcm.length-1,index+radius);start++) {
            let maximum=0; for(let i=0;i<Math.min(result.pcm.length,pcm.length-start);i++) maximum=Math.max(maximum,Math.abs(result.pcm[i]-pcm[start+i]));
            difference=Math.min(difference,maximum);
        }
        assert(difference<(info.codec==='aac'?.002:.00002),`${name} seek ${target} difference ${difference}`);
    }
    check(api.nk_media_decoder_stop(handle)); assert.equal(api.nk_media_decoder_read(handle,pcmAt,257n,readAt),-1n); assert.match(error(),/Cancelled/);
    check(api.nk_media_decoder_destroy(handle)); sources.delete(id);
    assert.equal(api.nk_media_decoder_read(handle,pcmAt,257n,readAt),-1n); assert.match(error(),/Closed/);
    console.log(`NATIVEKIT_MEDIA_WASM_FORMAT_DONE file=${name} frames=${pcm.length} seeks=5 accuracyFrames=${info.position_accuracy_frames} cancelled=true closed=true`);
}
const beforeBytes=bytesRead, {handle,id}=open('base.wav',5*1024*1024*1024);
check(api.nk_media_decoder_seek(handle,19199n,handleAt)); assert.equal(read(handle).pcm.length,1);
check(api.nk_media_decoder_destroy(handle)); sources.delete(id);
assert(bytesRead-beforeBytes<1024*1024); assert(api.memory.buffer.byteLength<=128*1024*1024);
assert.equal(api.nk_media_wasm_buffer(65536*8*4+8257),0);
console.log(`NATIVEKIT_MEDIA_WASM_DONE formats=10 seeks=50 sourceBytes=5368709120 bounded=true requests=${requests} memory=${api.memory.buffer.byteLength}`);
