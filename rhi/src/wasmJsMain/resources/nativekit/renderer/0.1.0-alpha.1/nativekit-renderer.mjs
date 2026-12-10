import {createCanvasRenderer, canvasRendererInUse, browserGpuAvailable} from "./nativekit-canvas2d.mjs";
export const abiVersion = 1;
let loaded = null;
const empty = new Int8Array(0);
const reply = (value = {}) => ({status: 0, message: "", frame: 0, closed: false,
    bridge: null, capabilities: null, pixels: empty, ...value});
const failure = error => reply({status: Number.isInteger(error?.status) ? error.status : -1,
    message: String(error?.message ?? error)});

async function load() {
    const controller = new AbortController();
    let timer;
    const deadline = new Promise((_, reject) => {
        timer = setTimeout(() => { controller.abort(); reject(new Error("GPU runtime loading timed out")); }, 30000);
    });
    try {
        return await Promise.race([deadline, (async () => {
            const module = await import("./renderer.js");
            const response = await fetch(new URL("./renderer_bg.wasm", import.meta.url),
                {signal: controller.signal, credentials: "same-origin"});
            if (!response.ok || !response.body) throw new Error("Cannot load GPU runtime: " + response.status);
            const reader = response.body.getReader(), chunks = []; let size = 0;
            try {
                while (true) {
                    const block = await reader.read(); if (block.done) break;
                    size += block.value.byteLength;
                    if (size > 8 * 1024 * 1024) throw new Error("GPU runtime exceeds its byte limit");
                    chunks.push(block.value);
                }
            } finally { await reader.cancel().catch(() => {}); reader.releaseLock(); }
            if (controller.signal.aborted) throw new Error("GPU runtime loading timed out");
            const bytes = new Uint8Array(size); let offset = 0;
            for (const chunk of chunks) { bytes.set(chunk, offset); offset += chunk.byteLength; }
            await module.default({module_or_path: bytes});
            if (typeof module.browserAbiVersion !== "function" || module.browserAbiVersion() !== abiVersion)
                throw {status: -6, message: "Unsupported browser renderer ABI"};
            return module;
        })()]);
    } finally { clearTimeout(timer); }
}

function bridge(owner) {
    let renderer = owner, failed = false;
    function access(operation) {
        if (!renderer) return failure({status: -2, message: "GPU context is closed"});
        if (failed) return failure({status: -4, message: "GPU context failed; close and reopen it"});
        try { return reply(operation(renderer)); }
        catch (error) {
            if (error instanceof WebAssembly.RuntimeError) {
                failed = true;
                return failure({status: -4, message: error.message});
            }
            return failure(error);
        }
    }
    return Object.freeze({
        info() { return access(value => ({capabilities: {backend: value.backend,
            renderer: value.adapterName || (value.backend === 5 ? "WebGPU" : "WebGL2"),
            hardwareAccelerated: value.hardwareAccelerated ?? null, maxTextureSize: value.maxTextureSize}})); },
        resize(width, height, scale) { return access(value => { value.resize(width, height, scale); }); },
        upload(low, high, width, height, mask, pixels) { return access(value => {
            value.upload(low >>> 0, high >>> 0, width, height, mask,
                new Uint8Array(pixels.buffer, pixels.byteOffset, pixels.byteLength));
        }); },
        removeImage(low, high) { return access(value => { value.removeImage(low >>> 0, high >>> 0); }); },
        render(clear, floats, integers) { return access(value => ({frame: value.render(clear >>> 0, floats,
            new Uint32Array(integers.buffer, integers.byteOffset, integers.length))})); },
        readPixels() {
            const controller = new AbortController();
            let pending;
            const started = access(value => { pending = value.readPixels(controller.signal); });
            const promise = started.status !== 0 ? Promise.resolve(started) : pending.then(
                pixels => reply({pixels: new Int8Array(pixels.buffer, pixels.byteOffset, pixels.byteLength)}), failure);
            return Object.freeze({promise, cancel() { controller.abort(); }});
        },
        close() {
            if (!renderer) return reply({closed: true});
            const previous = renderer;
            try {
                previous.close();
                renderer = null;
                previous.free();
                return reply({closed: true});
            } catch (error) { return {...failure(error), closed: renderer === null}; }
        },
    });
}

/** A factory owned by the SDK; application code never supplies a browser GPU adapter. */
export async function openRenderer(canvasId, width, height, scale, backend, software) {
    try {
        if (typeof document === "undefined") throw {status: -6, message: "A browser document is required"};
        if (![0,5,6,7].includes(backend)) throw {status:-6,message:"Unsupported browser renderer backend"};
        if (canvasRendererInUse(canvasId)) throw {status:-6,message:"Canvas already has an active NativeKit renderer"};
        if (backend===7 || backend===0&&!browserGpuAvailable())
            return reply({bridge:bridge(createCanvasRenderer(canvasId,width,height,scale))});
        loaded ??= load().catch(error => { loaded = null; throw error; });
        const module = await loaded;
        try {return reply({bridge: bridge(await module.WebRenderer.open(canvasId, width, height, scale, backend, software))});}
        catch (error) {
            if (backend===0 && error?.status===-4) {
                try {return reply({bridge:bridge(createCanvasRenderer(canvasId,width,height,scale))});}
                catch (_) { /* The window host can replace an irreversibly GPU-bound canvas. */ }
            }
            throw error;
        }
    } catch (error) { return failure(error); }
}
