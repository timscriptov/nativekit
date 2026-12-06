const MAX_MODULE_BYTES = 4 * 1024 * 1024;
const TIMEOUT_MS = 30000;
function reply(status, message = "", value = {}) {
    const signed = bytes => new Int8Array(bytes.buffer, bytes.byteOffset, bytes.byteLength);
    return {status, message, handle: value.handle ?? 0, entries: value.entries ?? [],
        bytes: value.bytes ? signed(value.bytes) : new Int8Array(0),
        chunks: (value.chunks ?? []).map(signed), verified: value.verified ?? false, flush: value.flush ?? false};
}
async function compile(url) {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), TIMEOUT_MS);
    try {
        const response = await fetch(url, {signal: controller.signal, credentials: "same-origin"});
        if (!response.ok || !response.body) throw new Error("Cannot load ZIP runtime: " + response.status);
        const reader = response.body.getReader(), chunks = []; let size = 0;
        try {
            while (true) {
                const block = await reader.read(); if (block.done) break;
                size += block.value.byteLength;
                if (size > MAX_MODULE_BYTES) throw new Error("ZIP runtime exceeds its module byte limit");
                chunks.push(block.value);
            }
        } finally { await reader.cancel().catch(() => {}); reader.releaseLock(); }
        const bytes = new Uint8Array(size); let offset = 0;
        for (const chunk of chunks) { bytes.set(chunk, offset); offset += chunk.byteLength; }
        const module = await WebAssembly.compile(bytes);
        if (controller.signal.aborted) throw new Error("ZIP runtime loading timed out");
        return module;
    } finally { clearTimeout(timer); }
}

/** Owns one worker. Replies are values so Kotlin receives structured statuses, including
 * a worker crash. The Kotlin owner serializes requests through reply and sink disposal. */
export async function openZipRuntime(wasmUrl = null, workerUrl = null) {
    const module = await compile(wasmUrl ?? new URL("./nativekit-zip.wasm", import.meta.url));
    const worker = new Worker(workerUrl ?? new URL("./nativekit-zip-worker.mjs", import.meta.url), {type: "module", name: "NativeKit ZIP"});
    const pending = new Map(); let next = 1, terminated = false, closing = null;
    function settle(id, value) {
        const request = pending.get(id); if (!request) return;
        clearTimeout(request.timer); pending.delete(id); request.resolve(value);
    }
    function terminate(message) {
        if (terminated) return;
        terminated = true; worker.terminate();
        for (const id of [...pending.keys()]) settle(id, reply(-127, message));
    }
    function call(op, args = {}, transfer = [], teardown = false) {
        if (terminated || (closing && !teardown)) return Promise.resolve(reply(-2, "ZIP worker is closed"));
        if (pending.size >= 16 || next > 0x7fffffff) return Promise.resolve(reply(-5, "ZIP request limit exceeded"));
        return new Promise(resolve => {
            const id = next++;
            const timer = setTimeout(() => terminate("ZIP worker operation timed out"), TIMEOUT_MS);
            pending.set(id, {resolve, timer});
            try { worker.postMessage({id, op, ...args}, transfer); }
            catch (error) { settle(id, reply(-1, String(error.message ?? error))); }
        });
    }
    worker.onmessage = ({data}) => {
        if (terminated) return;
        if (!data || !pending.has(data.id) || typeof data.ok !== "boolean") { terminate("Invalid ZIP worker response"); return; }
        try {
            settle(data.id, data.ok ? reply(0, "", data.result) : reply(data.error.status, data.error.message));
        } catch { terminate("Invalid ZIP worker payload"); }
    };
    worker.onerror = event => terminate(String(event.message ?? "ZIP worker failed"));
    worker.onmessageerror = () => terminate("ZIP worker message could not be decoded");
    const api = Object.freeze({
        openBlob(blob, limits) { return call("openBlob", {blob, limits}); },
        openOutput(limits) { return call("openOutput", {limits}); },
        openEntry(handle, index) { return call("openEntry", {handle, index}); },
        read(handle, maximum) { return call("read", {handle, maximum}); },
        start(handle, name, kind) { return call("start", {handle, name, kind}); },
        write(handle, bytes) {
            const copy = bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength);
            return call("write", {handle, bytes: copy}, [copy]);
        },
        finish(handle) { return call("finish", {handle}); },
        closeReader(handle) { return call("closeReader", {handle}, [], true); },
        closeEntry(handle) { return call("closeEntry", {handle}, [], true); },
        closeOutput(handle) { return call("closeOutput", {handle}, [], true); },
        close() {
            if (!closing) closing = (async () => {
                if (terminated) return reply(0);
                try { return await call("dispose", {}, [], true); }
                finally { terminate("ZIP worker is closed"); }
            })();
            return closing;
        },
    });
    try {
        const result = await call("init", {module});
        if (result.status !== 0) throw new Error(result.message);
        return api;
    } catch (error) { await api.close(); throw error; }
}
