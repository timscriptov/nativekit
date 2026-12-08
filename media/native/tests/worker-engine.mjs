import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {join} from 'node:path';
import {setImmediate} from 'node:timers/promises';
import {createMediaEngine} from '../../src/wasmJsMain/resources/nativekit/media/nativekit-media-engine.mjs';

const [driverPath, fixtures] = process.argv.slice(2);
assert(driverPath && fixtures, 'usage: worker-engine.mjs asyncified-driver.wasm fixture-directory');
const module = await WebAssembly.compile(readFileSync(driverPath)), sources = new Map();
let reads = 0;
const engine = createMediaEngine(module, {async read(id, position, destination) {
    await setImmediate();
    const bytes = sources.get(id); assert(bytes); assert(destination.length <= 65536);
    const count = Math.min(destination.length, 17, bytes.length-position);
    destination.set(bytes.subarray(position, position+count)); reads++; return count;
}});
let id = 0;
for (const name of ['base.wav','flac.flac','mp3.mp3','aac.m4a','alac.m4a','vorbis.ogg','aiff.aiff','caf.caf','webm.webm','mp2.mp2']) {
    const bytes = readFileSync(join(fixtures,name)); sources.set(++id,bytes);
    const opened = await engine.open(id,bytes.length,'{}'), info = JSON.parse(opened.info), pcm = [];
    assert.equal(info.sample_rate,48000); assert.equal(info.channels,1);
    let position = info.first_frame;
    while (true) {
        const value = await engine.read(opened.native,257,1);
        assert.equal(BigInt(value.firstFrame),BigInt(position)); assert(value.pcm.every(x=>Number.isFinite(x)&&Math.abs(x)<=1));
        pcm.push(...value.pcm); position+=value.frames;
        if(value.end) break; assert(value.frames>0);
    }
    assert(pcm.length>=18000&&pcm.length<22000,name); assert(pcm.some(x=>Math.abs(x)>.01),name);
    for (const index of [0,17,5000,15007,pcm.length-1]) {
        const target = info.first_frame+index, seek = await engine.seek(opened.native,String(target));
        assert.equal(seek.actual,String(target),name);
        const value = await engine.read(opened.native,257,1); assert.equal(value.firstFrame,String(target)); assert(value.frames>0);
        const radius = info.position_accuracy_frames===1?0:info.position_accuracy_frames; let difference = Infinity;
        for(let start=Math.max(0,index-radius);start<=Math.min(pcm.length-1,index+radius);start++) {
            let maximum = 0;
            for(let i=0;i<Math.min(value.frames,pcm.length-start);i++) maximum=Math.max(maximum,Math.abs(value.pcm[i]-pcm[start+i]));
            difference=Math.min(difference,maximum);
        }
        assert(difference<(info.codec==='aac'?.002:.00002),`${name} ${target}: ${difference}`);
    }
    engine.close(opened.native); sources.delete(id);
    console.log(`MEDIA_ASYNC_ENGINE_FORMAT_DONE file=${name} frames=${pcm.length} seeks=5`);
}
assert(reads>1000); assert.equal(sources.size,0);
console.log(`MEDIA_ASYNC_ENGINE_DONE formats=10 seeks=50 asyncReads=${reads}`);
