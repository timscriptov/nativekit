import {createTextEngine} from "./nativekit-text-engine.mjs";

let compiled = null;
async function load() {
    const controller = new AbortController(), timer = setTimeout(() => controller.abort(), 30000);
    try {
        const url = new URL("./nativekit-text.wasm", import.meta.url);
        if (url.protocol === "file:" && globalThis.process?.versions?.node) {
            const {readFile} = await import(/* webpackIgnore: true */ "node:fs/promises");
            const bytes = await readFile(url, {signal: controller.signal});
            if (bytes.length > 8 * 1024 * 1024) throw new Error("Text runtime exceeds its byte limit");
            const module = await WebAssembly.compile(bytes);
            if (controller.signal.aborted) throw new Error("Text runtime loading timed out");
            return module;
        }
        const response = await fetch(url, {signal: controller.signal, credentials: "same-origin"});
        if (!response.ok || !response.body) throw new Error("Cannot load text runtime: " + response.status);
        const reader = response.body.getReader(), chunks = []; let size = 0;
        try {
            while (true) {
                const block = await reader.read(); if (block.done) break;
                size += block.value.byteLength;
                if (size > 8 * 1024 * 1024) throw new Error("Text runtime exceeds its byte limit");
                chunks.push(block.value);
            }
        } finally { await reader.cancel().catch(() => {}); reader.releaseLock(); }
        const bytes = new Uint8Array(size); let offset = 0;
        for (const chunk of chunks) { bytes.set(chunk, offset); offset += chunk.byteLength; }
        const module = await WebAssembly.compile(bytes);
        if (controller.signal.aborted) throw new Error("Text runtime loading timed out");
        return module;
    } finally { clearTimeout(timer); }
}
const join = (low, high) => BigInt(low >>> 0) | (BigInt(high >>> 0) << 32n);
const signed = bytes => new Int8Array(bytes.buffer, bytes.byteOffset, bytes.byteLength);
function reply(operation) {
    try {
        const value = operation() ?? {};
        return {status: 0, message: "", low: value.handle === undefined ? 0 : Number(value.handle & 0xffffffffn) | 0,
            high: value.handle === undefined ? 0 : Number(value.handle >> 32n) | 0,
            metrics: value.metrics ?? null, caret: value.caret ?? null, bitmap: value.bitmap ?? null,
            integers: value.integers ?? new Int32Array(0), positions: value.positions ?? new Float32Array(0),
            bytes: value.bytes ? signed(value.bytes) : new Int8Array(0)};
    } catch (error) {
        return {status: Number.isInteger(error.status) ? error.status : -1, message: String(error.message ?? error),
            low: 0, high: 0, metrics: null, caret: null, bitmap: null,
            integers: new Int32Array(0), positions: new Float32Array(0), bytes: new Int8Array(0)};
    }
}

/** Each engine owns an independent Rust instance; only compiled code is cached. */
function engineBridge(engine) {
    return Object.freeze({
        addFont(bytes) { return reply(() => engine.addFont(bytes)); },
        layout(text, family, style) { return reply(() => engine.layout(text, family, style)); },
        layoutOptions(text, family, style, options) { return reply(() => engine.layout(text, family, style, options)); },
        attachments(low, high) { return reply(() => engine.attachments(join(low, high))); },
        glyphs(low, high) { return reply(() => engine.glyphs(join(low, high))); },
        boundaries(low, high) { return reply(() => ({integers: engine.boundaries(join(low, high))})); },
        caret(low, high, offset, affinity) { return reply(() => ({caret: engine.caret(join(low, high), offset, affinity)})); },
        hit(low, high, x, y) { return reply(() => ({caret: engine.hit(join(low, high), x, y)})); },
        selection(low, high, start, end) { return reply(() => ({positions: engine.selection(join(low, high), start, end)})); },
        glyph(low, high) { return reply(() => { const bitmap = engine.glyph(join(low, high)); return {bitmap, bytes: bitmap.bytes}; }); },
        raster(low, high, color, padding) { return reply(() => { const bitmap = engine.raster(join(low, high), color, padding); return {bitmap: {...bitmap, format: 1}, bytes: bitmap.bytes}; }); },
        release(low, high) { return reply(() => engine.release(join(low, high))); },
        close() { return reply(() => engine.close()); },
    });
}

export async function openTextRuntime() {
    compiled ??= load().catch(error => { compiled = null; throw error; });
    const module = await compiled;
    let closed = false;
    return Object.freeze({
        create(locale = "en") {
            if (closed) return {status: -2, message: "Text runtime is closed", bridge: null};
            try { return {status: 0, message: "", bridge: engineBridge(createTextEngine(module, locale))}; }
            catch (error) { return {status: Number.isInteger(error.status) ? error.status : -1, message: String(error.message ?? error), bridge: null}; }
        },
        close() { closed = true; },
    });
}
