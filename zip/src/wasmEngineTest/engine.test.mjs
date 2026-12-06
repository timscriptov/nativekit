import test from "node:test";
import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
import {pathToFileURL} from "node:url";
import {createZipEngine, ZipEngineError} from "../wasmJsMain/resources/nativekit/zip/nativekit-zip-engine.mjs";

const module = await WebAssembly.compile(readFileSync(process.env.NATIVEKIT_ZIP_WASM));
const {createZipBindings} = await import(pathToFileURL(process.env.NATIVEKIT_ZIP_BINDINGS).href);
function engine() {
    const sources = new Map(), output = [];
    let failed = false, writes = 0, reads = 0, maximumRead = 0, maximumWrite = 0;
    const failure = new Error("Output device failed");
    const runtime = createZipEngine(module, {
        read(id, position, destination) {
            reads++; maximumRead = Math.max(maximumRead, destination.length);
            const source = sources.get(id);
            if (!source) throw new Error("ZIP source context was released");
            const count = Math.min(destination.length, source.length - position);
            destination.set(source.subarray(position, position + count)); return count;
        },
        write(id, bytes) {
            assert.equal(id, 1);
            if (failed) throw failure;
            writes++; maximumWrite = Math.max(maximumWrite, bytes.length);
            output.push(bytes); return bytes.length;
        },
        flush() { return 0; },
    }, createZipBindings);
    return {runtime, sources, output, failure, fail: () => { failed = true; },
        counts: () => ({writes, reads, maximumRead, maximumWrite}),
        bytes: () => {
            const bytes = new Uint8Array(output.reduce((total, part) => total + part.length, 0));
            let offset = 0; for (const part of output) { bytes.set(part, offset); offset += part.length; }
            return bytes;
        }};
}
function fixture(value, compression = 1) {
    const env = engine(), writer = env.runtime.openOutput(1);
    env.runtime.start(writer, "folder/данные.bin", compression);
    for (let i = 0; i < value.length; i += 65536) env.runtime.write(writer, value.subarray(i, i + 65536));
    env.runtime.finish(writer);
    return env.bytes();
}
async function attach(env, bytes) { env.sources.set(1, bytes); return env.runtime.openBlob(1, bytes.length); }

test("real Rust/Wasm streams ZIP64 Stored and Deflated with owned blocks and verified EOF", async () => {
    const value = Uint8Array.from({length: 190000}, (_, i) => (i * 17 + Math.floor(i / 31)) & 255);
    for (const kind of [0, 1]) {
        const env = engine(), reader = await attach(env, fixture(value, kind));
        const entry = env.runtime.entries(reader)[0];
        assert.equal(entry.name, "folder/данные.bin"); assert.equal(entry.safeName, entry.name);
        assert.equal(entry.size, value.length); assert.equal(entry.compression, kind ? 8 : 0);
        const stream = env.runtime.openEntry(reader, 0), second = env.runtime.openEntry(reader, 0);
        const result = new Uint8Array(value.length); let offset = 0;
        const first = await env.runtime.readEntry(stream, 257); assert.equal(first.verified, false);
        const snapshot = first.bytes.slice(); result.set(first.bytes); offset += first.bytes.length;
        while (true) {
            const block = await env.runtime.readEntry(stream);
            if (!block.bytes.length) { assert.equal(block.verified, true); break; }
            assert.equal(block.verified, false); result.set(block.bytes, offset); offset += block.bytes.length;
        }
        assert.deepEqual(result, value); assert.deepEqual(first.bytes, snapshot);
        assert.deepEqual((await env.runtime.readEntry(second, 1)).bytes, value.subarray(0, 1));
        env.runtime.closeReader(reader); env.runtime.closeEntry(stream); env.runtime.closeEntry(second);
        assert.ok(env.counts().maximumRead <= 65536);
    }
});

test("CRC corruption is terminal and never becomes verified", async () => {
    const text = "NativeKit unique CRC sample", value = new TextEncoder().encode(text);
    const bytes = fixture(value, 0);
    const offset = Buffer.from(bytes).indexOf(Buffer.from(value)); assert.ok(offset > 0);
    bytes[offset] ^= 0x80;
    const env = engine(), reader = await attach(env, bytes), stream = env.runtime.openEntry(reader, 0);
    assert.equal((await env.runtime.readEntry(stream)).verified, false);
    await assert.rejects(() => env.runtime.readEntry(stream), ZipEngineError);
    await assert.rejects(() => env.runtime.readEntry(stream), ZipEngineError);
    env.runtime.closeReader(reader);
});

test("output failure retains its cause and abort never finalizes the prefix", async () => {
    const env = engine(), writer = env.runtime.openOutput(1);
    env.runtime.start(writer, "file.txt", 0); const before = env.bytes();
    env.fail();
    assert.throws(() => env.runtime.write(writer, Uint8Array.of(17)), error => error.cause === env.failure);
    env.runtime.closeOutput(writer); env.runtime.closeOutput(writer);
    assert.deepEqual(env.bytes(), before); assert.ok(env.counts().maximumWrite <= 65536);
    await assert.rejects(() => attach(engine(), before), ZipEngineError);
});

test("metadata limits and unsafe or malformed names fail before unbounded allocation", async () => {
    const env = engine(), bytes = fixture(Uint8Array.of(1)); env.sources.set(1, bytes);
    const limits = [0, 4096, 4194304, 67108864, 17179869184, 4294967296, 8589934592];
    await assert.rejects(() => env.runtime.openBlob(1, bytes.length, limits), error => error.status === -5);
    assert.throws(() => env.runtime.openOutput(1, [...limits.slice(0, 6), Number.MAX_SAFE_INTEGER]), RangeError);
    const writer = env.runtime.openOutput(1);
    assert.throws(() => env.runtime.start(writer, "../escape"), ZipEngineError);
    assert.throws(() => env.runtime.start(writer, "a\ud800"), TypeError);
    env.runtime.start(writer, "valid"); env.runtime.finish(writer);
});

test("independent instances keep their memory and handles separate; owner close stops all input callbacks", async () => {
    const value = Uint8Array.of(1, 2, 3), a = engine(), b = engine();
    const encoded = fixture(value), first = await attach(a, encoded), second = await attach(b, encoded);
    const child = a.runtime.openEntry(first, 0), other = b.runtime.openEntry(second, 0);
    a.runtime.closeReader(first); a.sources.clear(); const count = a.counts().reads;
    await assert.rejects(() => a.runtime.readEntry(child), error => error.status === -2);
    assert.equal(a.counts().reads, count);
    assert.deepEqual((await b.runtime.readEntry(other)).bytes, value);
    assert.equal((await b.runtime.readEntry(other)).verified, true);
    b.runtime.closeReader(second); a.runtime.closeEntry(child);
});

test("asynchronous random input beyond four GiB suspends the actual Rust parser without spooling", async () => {
    const value = new TextEncoder().encode("generic async source"), encoded = fixture(value);
    const prefix = 4 * 1024 * 1024 * 1024 + 17; let reads = 0, bytes = 0;
    const runtime = createZipEngine(module, {
        async read(id, position, destination) {
            await new Promise(resolve => setTimeout(resolve, 1)); reads++; bytes += destination.length;
            const count = Math.min(destination.length, prefix + encoded.length - position);
            destination.fill(0);
            const from = Math.max(position, prefix), end = Math.min(position + count, prefix + encoded.length);
            if (from < end) destination.set(encoded.subarray(from - prefix, end - prefix), from - position);
            return count;
        }, write() { throw new Error("Unused output"); }, flush() { return 0; },
    }, createZipBindings);
    const archive = await runtime.openBlob(1, prefix + encoded.length), entry = runtime.openEntry(archive, 0);
    assert.deepEqual((await runtime.readEntry(entry)).bytes, value);
    assert.equal((await runtime.readEntry(entry)).verified, true);
    runtime.closeReader(archive);
    assert.ok(reads > 1); assert.ok(bytes < 256 * 1024);
});

test("a rejected asynchronous source unwinds Rust and leaves the runtime usable", async () => {
    const failure = new Error("Input device failed");
    const runtime = createZipEngine(module, {
        async read() { throw failure; }, write(id, bytes) { return bytes.length; }, flush() { return 0; },
    }, createZipBindings);
    await assert.rejects(() => runtime.openBlob(1, 1024), error => error.cause === failure);
    const writer = runtime.openOutput(1);
    runtime.start(writer, "after-failure", 0); runtime.finish(writer);
});

test("large retained metadata survives allocator growth between asynchronous reads", async () => {
    const env = engine(), writer = env.runtime.openOutput(1);
    for (let i = 0; i < 400; i++) {
        env.runtime.start(writer, "x".repeat(3000) + i, 0);
        env.runtime.write(writer, Uint8Array.of(i & 255));
    }
    env.runtime.finish(writer);
    const bytes = env.bytes();
    const runtime = createZipEngine(module, {
        async read(id, position, destination) {
            const count = Math.min(destination.length, bytes.length - position);
            destination.set(bytes.subarray(position, position + count)); return count;
        }, write() { throw new Error("Unused output"); }, flush() { return 0; },
    }, createZipBindings);
    const archive = await runtime.openBlob(1, bytes.length), entries = runtime.entries(archive);
    assert.equal(entries.length, 400);
    assert.equal(entries[399].name, "x".repeat(3000) + 399);
    const entry = runtime.openEntry(archive, 399);
    assert.deepEqual((await runtime.readEntry(entry)).bytes, Uint8Array.of(399 & 255));
    assert.equal((await runtime.readEntry(entry)).verified, true);
    runtime.closeReader(archive);
});
