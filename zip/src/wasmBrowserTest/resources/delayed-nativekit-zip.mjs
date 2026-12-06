import {openZipRuntime as open} from "./nativekit-zip.mjs";
let entered, releaseGate, disposed;
const opened = new Promise(resolve => { entered = resolve; });
const gate = new Promise(resolve => { releaseGate = resolve; });
const stopped = new Promise(resolve => { disposed = resolve; });
export function created() { return opened; }
export function release() { releaseGate(); }
export function closed() { return stopped; }
export async function openZipRuntime(wasmUrl, workerUrl) {
    const api = await open(wasmUrl, workerUrl);
    entered(); await gate;
    return {...api, async close() { try { return await api.close(); } finally { disposed(); } }};
}
