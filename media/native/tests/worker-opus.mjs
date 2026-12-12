import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {join} from 'node:path';
import {setImmediate} from 'node:timers/promises';
import {createMediaEngine} from '../../src/wasmJsMain/resources/nativekit/media/nativekit-media-engine.mjs';

const [driverPath, fixtures] = process.argv.slice(2);
assert(driverPath && fixtures, 'usage: worker-opus.mjs asyncified-driver.wasm reference-fixtures');
const module = await WebAssembly.compile(readFileSync(driverPath)), sources = new Map();
let reads=0, id=0;
const engine=createMediaEngine(module,{async read(id,position,destination) {
    await setImmediate();
    const bytes=sources.get(id); assert(bytes); assert(destination.length<=65536);
    const count=Math.min(destination.length,97,bytes.length-position);
    destination.set(bytes.subarray(position,position+count)); reads++; return count;
}});
for (const [name,channels] of [['chrome-opus-transient.webm',1],['celt.opus',2],['celt.webm',2],['live.webm',2],['laced-xiph.webm',2],['laced-fixed.webm',2],['laced-ebml.webm',2],['celt.mp4',2],['silk.opus',1],['hybrid.opus',1],['surround.opus',6],['gain.opus',2],['gain.mp4',2],['channels-3.opus',3],['channels-4.opus',4],['channels-5.opus',5],['channels-7.opus',7],['channels-8.opus',8]]) {
    const bytes=readFileSync(join(fixtures,name));sources.set(++id,bytes);
    const opened=await engine.open(id,bytes.length,'{}');
    try {
        const info=JSON.parse(opened.info), reference=readFileSync(join(fixtures,`${name}.f32`)), pcm=[];
        assert.equal(info.codec,'opus'); assert.equal(info.sample_rate,48000); assert.equal(info.channels,channels);
        let position=0, error=0;
        while(true) {
            const value=await engine.read(opened.native,257,channels);
            assert.equal(value.firstFrame,String(position));position+=value.frames;
            for(const sample of value.pcm) {
                assert(Number.isFinite(sample)&&Math.abs(sample)<=1);
                assert(pcm.length*4<reference.length);
                error=Math.max(error,Math.abs(sample-reference.readFloatLE(pcm.length*4)));pcm.push(sample);
            }
            if(value.end) break;assert(value.frames>0);
        }
        assert.equal(pcm.length*4,reference.length);assert(error<.0001,`${name} reference ${error}`);
        for(const target of [0,17,10001,position-1]) {
            assert.equal((await engine.seek(opened.native,String(target))).actual,String(target));
            const value=await engine.read(opened.native,257,channels);assert.equal(value.firstFrame,String(target));assert(value.frames>0);
            assert(value.pcm.every((x,i)=>Math.abs(x-pcm[target*channels+i])<.0001),`${name} seek ${target}`);
        }
        console.log(`MEDIA_OPUS_WASM_REFERENCE_DONE file=${name} frames=${position} channels=${channels} maxdiff=${error} seeks=4`);
    } finally {engine.close(opened.native);sources.delete(id);}
}
const bytes=readFileSync(join(fixtures,'chrome-opus-gap.webm'));
sources.set(++id,bytes);
const opened=await engine.open(id,bytes.length,'{}');
try {
    const reference=readFileSync(join(fixtures,'chrome-opus-transient.webm.f32'));
    let position=0, error=0;
    while(true) {
        const value=await engine.read(opened.native,257,1);
        assert.equal(value.firstFrame,String(position+(position>=2880?480:0)));
        for(const sample of value.pcm) {
            assert(Number.isFinite(sample)&&Math.abs(sample)<=1);
            error=Math.max(error,Math.abs(sample-reference.readFloatLE(position++*4)));
        }
        if(value.end)break;assert(value.frames>0);
    }
    assert.equal(position,43200);assert(error<.0001);
    for(const [target,actual,payload] of [[2879,2879,2879],[2880,3360,2880],[3359,3360,2880],[3360,3360,2880],[3377,3377,2897]]) {
        assert.equal((await engine.seek(opened.native,String(target))).actual,String(actual));
        const value=await engine.read(opened.native,257,1);
        assert.equal(value.firstFrame,String(actual));assert(value.frames>0);
        assert(value.pcm.every((x,i)=>Math.abs(x-reference.readFloatLE((payload+i)*4))<.0001));
    }
    console.log(`MEDIA_OPUS_WASM_GAP_DONE frames=${position} gapFrames=480 maxdiff=${error} seeks=5`);
} finally {engine.close(opened.native);sources.delete(id);}
assert(reads>1000);assert.equal(sources.size,0);
console.log(`MEDIA_OPUS_WASM_DONE formats=18 seeks=72 asyncReads=${reads}`);
