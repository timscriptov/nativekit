const MAX_TEXT = 7089, MAX_BINARY = 2953, MAX_CELLS = 177 * 177;
const MAX_EDGE = 16384, MAX_PIXELS = 16 * 1024 * 1024, MAX_INPUT = 128 * 1024 * 1024;
const decoder = new TextDecoder("utf-8");

async function loadBytes(url) {
    if (url.protocol === "file:" && globalThis.process?.versions?.node) {
        return (await import("node:fs/promises")).readFile(url);
    }
    const response = await fetch(url);
    if (!response.ok) throw new Error(`QR runtime download failed (${response.status})`);
    return new Uint8Array(await response.arrayBuffer());
}

/** One owned Rust/Wasm decoder. No camera, DOM, application bridge or global mutable registry. */
export async function openQr(wasmUrl = null) {
    return (await loadQrRuntime(wasmUrl)).createCodec();
}

/** The shared object retains compiled code, while every codec gets its own linear memory. */
export async function loadQrRuntime(wasmUrl = null) {
    const url = new URL(wasmUrl ?? "./nativekit-qr.wasm", import.meta.url);
    const module = await WebAssembly.compile(await loadBytes(url));
    return { createCodec() { return createCodec(new WebAssembly.Instance(module, {}).exports); } };
}

function createCodec(e) {
    for (const name of ["nk_qr_abi_version", "nk_qr_last_error", "nk_qr_wasm_buffer", "nk_qr_encode",
        "nk_qr_decoder_create", "nk_qr_decoder_destroy", "nk_qr_decode", "nk_qr_result_info", "nk_qr_result_copy"]) {
        if (typeof e[name] !== "function") throw new Error(`Missing QR runtime symbol ${name}`);
    }
    if (!(e.memory instanceof WebAssembly.Memory) || e.nk_qr_abi_version() !== 1) throw new Error("Unsupported QR runtime ABI");
    const view = () => new DataView(e.memory.buffer);
    function reserve(length) {
        const address = e.nk_qr_wasm_buffer(Math.max(8192, length)) >>> 0;
        if (!address) throw new Error("Cannot allocate QR workspace");
        return address;
    }
    function status(code) {
        let message = "";
        if (code !== 0) {
            const start = e.nk_qr_last_error() >>> 0;
            const bytes = new Uint8Array(e.memory.buffer);
            let end = start;
            while (end < bytes.length && end - start < 4096 && bytes[end] !== 0) end++;
            message = decoder.decode(bytes.subarray(start, end));
        }
        return { status: code, message };
    }
    function copied(address, length) {
        // A result must not borrow memory that reserve or a later decode can invalidate.
        return new Int8Array(e.memory.buffer.slice(address, address + length));
    }
    let base = reserve(8192);
    const created = status(e.nk_qr_decoder_create(base));
    if (created.status !== 0) throw new Error(created.message);
    const handle = view().getBigUint64(base, true);
    if (handle === 0n) throw new Error("Runtime returned an empty QR decoder");
    let closed = false;
    const alive = () => { if (closed) throw new Error("QR codec is closed"); };
    return {
        encode(bytes, mode, correction) {
            alive();
            if (!(bytes instanceof Int8Array) || (mode !== 0 && mode !== 1) ||
                !Number.isInteger(correction) || correction < 0 || correction > 3 ||
                bytes.length > (mode === 0 ? MAX_TEXT : MAX_BINARY)) throw new TypeError("Invalid QR payload");
            base = reserve(16 + bytes.length + MAX_CELLS);
            const input = base + 16, output = input + bytes.length;
            new Int8Array(e.memory.buffer, input, bytes.length).set(bytes);
            const result = status(e.nk_qr_encode(input, bytes.length, mode, correction, base, output, MAX_CELLS));
            if (result.status !== 0) return { ...result, size: 0, modules: new Int8Array(0) };
            const size = view().getUint32(base, true), cells = view().getUint32(base + 4, true);
            if (size < 21 || size > 177 || cells !== size * size) throw new Error("Invalid QR matrix from runtime");
            return { ...result, size, modules: copied(output, cells) };
        },
        decode(width, height, stride, channels, pixels) {
            alive();
            if (!Number.isInteger(width) || !Number.isInteger(height) || width < 1 || height < 1 ||
                width > MAX_EDGE || height > MAX_EDGE || width * height > MAX_PIXELS ||
                !Number.isInteger(stride) || (channels !== 1 && channels !== 4) || stride < width * channels ||
                !(pixels instanceof Int8Array)) throw new TypeError("Invalid QR image");
            const length = (height - 1) * stride + width * channels;
            if (!Number.isSafeInteger(length) || length > MAX_INPUT || pixels.length < length) throw new TypeError("Invalid QR image length");
            base = reserve(length + 64);
            new Int8Array(e.memory.buffer, base + 64, length).set(pixels.subarray(0, length));
            const result = status(e.nk_qr_decode(handle, width, height, stride, channels, base + 64, length, base));
            if (result.status !== 0) return { ...result, values: [] };
            const count = view().getUint32(base, true);
            if (count > 64) throw new Error("Invalid QR result count");
            const values = [];
            for (let index = 0; index < count; index++) {
                let info = status(e.nk_qr_result_info(handle, index, base + 8));
                if (info.status !== 0) return { ...info, values: [] };
                const length = view().getUint32(base + 8, true);
                if (length > MAX_TEXT || view().getUint32(base + 12, true) !== 0) throw new Error("Invalid QR result from runtime");
                const corners = new Int32Array(8);
                for (let i = 0; i < 8; i++) corners[i] = view().getInt32(base + 16 + i * 4, true);
                info = status(e.nk_qr_result_copy(handle, index, base + 64, length));
                if (info.status !== 0) return { ...info, values: [] };
                values.push({ payload: copied(base + 64, length), corners });
            }
            return { ...result, values };
        },
        close() {
            if (closed) return { status: 0, message: "" };
            const result = status(e.nk_qr_decoder_destroy(handle));
            closed = true;
            return result;
        },
    };
}
