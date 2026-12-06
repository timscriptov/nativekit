import {createZipEngine, ZipEngineError} from "./nativekit-zip-engine.mjs";
import {createZipBindings} from "./nativekit-zip-bindings.mjs";

const MAX_RESOURCES = 1024, OUTPUT_WINDOW = 8 * 1024 * 1024;
const handles = new Map(), blobs = new Map(), outputs = new Map();
const sources = new Map(), reads = new Map(), cache = new Map();
const CACHE_BYTES = 512 * 1024;
let cachedBytes = 0, nextRead = 1;
let engine = null, reader = null, nextHandle = 1, disposed = false;
function unavailable() { return new ZipEngineError(-2, "ZIP resource is closed"); }
function resource(id, kind) {
    const value = handles.get(id);
    if (!value || value.kind !== kind) throw unavailable();
    return value;
}
function allocate() {
    if (handles.size >= MAX_RESOURCES || nextHandle > 0x7fffffff) throw new ZipEngineError(-5, "ZIP worker resource limit reached");
    return nextHandle++;
}
function output(id) { const result = outputs.get(id); if (!result) throw unavailable(); return result; }
function clearWindow(window) { window.chunks = []; window.bytes = 0; window.flush = false; }
function drain(window) {
    const result = {chunks: window.chunks, flush: window.flush}; clearWindow(window); return result;
}
function closeReader(id) {
    if (!handles.has(id)) return {};
    engine.closeReader(resource(id, "reader").native);
    handles.delete(id); blobs.delete(id); sources.delete(id);
    for (const [key, block] of cache) if (block.source === id) { cachedBytes -= block.bytes.length; cache.delete(key); }
    for (const [child, value] of handles) if (value.parent === id) handles.delete(child);
    return {};
}
function closeOutput(id) {
    if (!handles.has(id)) return {};
    engine.closeOutput(resource(id, "writer").native);
    handles.delete(id); outputs.delete(id); return {};
}
function readSource(id, position, destination) {
    const source = sources.get(id);
    if (!source) throw unavailable();
    const count = Math.max(0, Math.min(destination.length, source.size - position));
    function fill(done) {
        while (done < count) {
            const at = position + done;
            let hit = null;
            for (const [key, block] of cache) {
                if (block.source === id && block.start <= at && at < block.start + block.bytes.length) {
                    hit = block; cache.delete(key); cache.set(key, block); break;
                }
            }
            if (hit) {
                const offset = at - hit.start, length = Math.min(count - done, hit.bytes.length - offset);
                destination.set(hit.bytes.subarray(offset, offset + length), done); done += length;
            } else {
                const start = Math.floor(at / 4096) * 4096;
                const length = Math.min(65536, Math.max(4096, Math.ceil((at - start + count - done) / 4096) * 4096), source.size - start);
                if (nextRead > 0x7fffffff) throw new Error("ZIP source request range exhausted");
                const readId = nextRead++;
                return new Promise((resolve, reject) => {
                    reads.set(readId, {resolve, reject, length});
                    self.postMessage({readId, sourceId: source.main, position: start, length});
                }).then(bytes => {
                    while (cachedBytes + bytes.length > CACHE_BYTES) {
                        const key = cache.keys().next().value; cachedBytes -= cache.get(key).bytes.length; cache.delete(key);
                    }
                    const key = id + ":" + start;
                    const prior = cache.get(key); if (prior) cachedBytes -= prior.bytes.length;
                    cache.set(key, {source: id, start, bytes}); cachedBytes += bytes.length;
                    return fill(done);
                });
            }
        }
        return count;
    }
    return fill(0);
}
async function invoke(message) {
    if (message.op === "init") {
        if (engine || disposed) throw new Error("ZIP worker is already initialized or closed");
        reader = new FileReaderSync();
        engine = createZipEngine(message.module, {
            read(id, position, destination) {
                if (sources.has(id)) return readSource(id, position, destination);
                const blob = blobs.get(id);
                if (!blob) throw unavailable();
                const data = new Uint8Array(reader.readAsArrayBuffer(blob.slice(position, position + destination.length)));
                if (data.length > destination.length) throw new Error("Blob range exceeded its requested size");
                destination.set(data); return data.length;
            },
            write(id, bytes) {
                const window = output(id);
                if (window.bytes + bytes.length > OUTPUT_WINDOW) throw new ZipEngineError(-5, "ZIP output window exceeded");
                window.chunks.push(bytes); window.bytes += bytes.length; return bytes.length;
            },
            flush(id) { output(id).flush = true; return 0; },
        }, createZipBindings);
        return {};
    }
    if (!engine || disposed) throw unavailable();
    switch (message.op) {
        case "openBlob": {
            if (!(message.blob instanceof Blob)) throw new TypeError("ZIP input must be a Blob");
            const id = allocate(); blobs.set(id, message.blob); let native = null;
            try {
                native = await engine.openBlob(id, message.blob.size, message.limits);
                const entries = engine.entries(native);
                handles.set(id, {kind: "reader", native}); return {handle: id, entries};
            } catch (error) {
                if (native !== null) engine.closeReader(native);
                blobs.delete(id); throw error;
            }
        }
        case "openSource": {
            if (!Number.isSafeInteger(message.size) || message.size < 0 || !Number.isInteger(message.sourceId) || message.sourceId <= 0) throw new TypeError("Invalid ZIP source");
            const id = allocate(); sources.set(id, {main: message.sourceId, size: message.size}); let native = null;
            try {
                native = await engine.openBlob(id, message.size, message.limits);
                const entries = engine.entries(native);
                handles.set(id, {kind: "reader", native}); return {handle: id, entries};
            } catch (error) {
                if (native !== null) engine.closeReader(native);
                sources.delete(id);
                for (const [key, block] of cache) if (block.source === id) { cachedBytes -= block.bytes.length; cache.delete(key); }
                throw error;
            }
        }
        case "openEntry": {
            const archive = resource(message.handle, "reader"), id = allocate();
            const native = engine.openEntry(archive.native, message.index);
            handles.set(id, {kind: "entry", native, parent: message.handle}); return {handle: id};
        }
        case "read": return engine.readEntry(resource(message.handle, "entry").native, message.maximum);
        case "closeEntry": {
            if (handles.has(message.handle)) {
                engine.closeEntry(resource(message.handle, "entry").native); handles.delete(message.handle);
            }
            return {};
        }
        case "closeReader": return closeReader(message.handle);
        case "openOutput": {
            const id = allocate(); outputs.set(id, {chunks: [], bytes: 0, flush: false});
            try {
                const native = engine.openOutput(id, message.limits);
                handles.set(id, {kind: "writer", native}); return {handle: id};
            } catch (error) { outputs.delete(id); throw error; }
        }
        case "start": case "write": case "finish": {
            const writer = resource(message.handle, "writer"), window = output(message.handle);
            try {
                if (message.op === "start") engine.start(writer.native, message.name, message.kind);
                else if (message.op === "write") engine.write(writer.native, new Uint8Array(message.bytes));
                else engine.finish(writer.native);
                return drain(window);
            } catch (error) { clearWindow(window); throw error; }
            finally {
                // Rust finish consumes its handle on success or failure.
                if (message.op === "finish") { handles.delete(message.handle); outputs.delete(message.handle); }
            }
        }
        case "closeOutput": return closeOutput(message.handle);
        case "dispose": {
            let failure = null;
            for (const [id, value] of [...handles]) {
                if (!handles.has(id)) continue;
                try {
                    if (value.kind === "reader") closeReader(id);
                    else if (value.kind === "writer") closeOutput(id);
                    else { engine.closeEntry(value.native); handles.delete(id); }
                } catch (error) { failure ??= error; }
            }
            disposed = true; engine = null; reader = null;
            handles.clear(); blobs.clear(); outputs.clear(); sources.clear(); cache.clear(); cachedBytes = 0;
            for (const read of reads.values()) read.reject(unavailable()); reads.clear();
            if (failure) throw failure;
            return {};
        }
        default: throw new TypeError("Unknown ZIP worker operation");
    }
}
let operations = Promise.resolve();
self.onmessage = event => {
    const message = event.data;
    if (message?.op === "sourceReply") {
        const request = reads.get(message.readId); if (!request) return;
        reads.delete(message.readId);
        if (message.ok) {
            const bytes = new Uint8Array(message.bytes);
            if (bytes.length !== request.length) request.reject(new Error("ZIP source returned a truncated range"));
            else request.resolve(bytes);
        } else request.reject(new Error(String(message.message ?? "ZIP source read failed")));
        return;
    }
    if (!message || !Number.isInteger(message.id) || message.id <= 0) return;
    operations = operations.then(async () => {
    try {
        const result = await invoke(message);
        const buffers = [];
        if (result.bytes) buffers.push(result.bytes.buffer);
        for (const chunk of result.chunks ?? []) buffers.push(chunk.buffer);
        self.postMessage({id: message.id, ok: true, result}, buffers);
    } catch (error) {
        self.postMessage({id: message.id, ok: false, error: {
            status: Number.isInteger(error.status) ? error.status : -1,
            name: String(error.name ?? "Error"), message: String(error.message ?? error),
        }});
    }
    });
};
