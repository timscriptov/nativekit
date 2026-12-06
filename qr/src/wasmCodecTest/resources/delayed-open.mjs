import {openQr as realOpen} from "./nativekit-qr.mjs";
export let opened = 0, closed = 0;
let unblock;
const gate = new Promise(resolve => { unblock = resolve; });
export function release() { unblock(); }
export async function openQr() {
    const codec = await realOpen();
    opened++;
    await gate;
    return {...codec, close() { closed++; return codec.close(); }};
}
