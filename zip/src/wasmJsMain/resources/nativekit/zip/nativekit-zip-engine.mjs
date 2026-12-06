const encoder = new TextEncoder();
const decoder = new TextDecoder("utf-8", {fatal: true});
const defaults = Object.freeze([10000, 4096, 4 * 1024 * 1024, 64 * 1024 * 1024,
    16 * 1024 ** 3, 4 * 1024 ** 3, 8 * 1024 ** 3]);

export class ZipEngineError extends Error {
    constructor(status, message, cause) { super(message, {cause}); this.name = "ZipEngineError"; this.status = status; }
}
function integer(value, maximum = Number.MAX_SAFE_INTEGER) {
    if (!Number.isSafeInteger(value) || value < 0 || value > maximum) throw new RangeError("Invalid ZIP integer");
    return value;
}
function utf8(text) {
    if (typeof text !== "string") throw new TypeError("ZIP names must be strings");
    for (let i = 0; i < text.length; i++) {
        const c = text.charCodeAt(i);
        if (c >= 0xd800 && c <= 0xdbff) {
            const next = text.charCodeAt(++i);
            if (!(next >= 0xdc00 && next <= 0xdfff)) throw new TypeError("Unpaired ZIP name surrogate");
        } else if (c >= 0xdc00 && c <= 0xdfff) throw new TypeError("Unpaired ZIP name surrogate");
    }
    return encoder.encode(text);
}

/** One independent instance per engine. Host reads are synchronous worker-only ranges;
 * writes consume owned blocks into a bounded window drained between engine operations. */
export function createZipEngine(module, host, createBindings) {
    let instance;
    let asynchronous = null;
    let hostFailure = null;
    const memory = () => instance.exports.memory.buffer;
    const binding = createBindings();
    const callbacks = {
        read_blob(id, position, pointer, length) {
            if (asynchronous?.rewinding()) return asynchronous.restore();
            try {
                const value = host.read(id, Number(position), new Uint8Array(memory(), pointer >>> 0, length >>> 0));
                if (value && typeof value.then === "function") {
                    if (!asynchronous) throw new Error("ZIP module does not support asynchronous sources");
                    return asynchronous.suspend(Promise.resolve(value).catch(error => { hostFailure = error; return -1; }));
                }
                return value;
            }
            catch (error) { hostFailure = error; return -1; }
        },
        write_output(id, pointer, length) {
            try { return host.write(id, new Uint8Array(memory(), pointer >>> 0, length >>> 0).slice()); }
            catch (error) { hostFailure = error; return -1; }
        },
        flush_output(id) {
            try { return host.flush(id); } catch (error) { hostFailure = error; return -1; }
        },
    };
    instance = new WebAssembly.Instance(module, {
        nativekit_zip_host: callbacks,
        "./nativekit-zip_bg.js": binding.imports,
    });
    binding.bind(instance.exports);
    instance.exports.__wbindgen_start();
    const api = instance.exports;
    if (api.nk_zip_abi_version() !== 1) throw new Error("Unsupported ZIP ABI");
    if (api.asyncify_get_state) asynchronous = asyncCalls(api);
    function workspace(bytes) {
        if (asynchronous?.busy()) throw new Error("ZIP read operation is already active");
        const address = api.nk_zip_wasm_buffer(integer(bytes, 128 * 1024)) >>> 0;
        if (!address) throw new Error("Cannot allocate ZIP workspace");
        return address;
    }
    function check(status) {
        if (status === 0) return;
        const first = api.nk_zip_last_error() >>> 0;
        const bytes = new Uint8Array(memory());
        let last = first;
        while (last < bytes.length && last - first < 8192 && bytes[last]) last++;
        const message = decoder.decode(bytes.subarray(first, last));
        throw new ZipEngineError(status, hostFailure ? String(hostFailure.message ?? hostFailure) : message, hostFailure);
    }
    function call(operation) {
        if (asynchronous?.busy()) throw new Error("ZIP read operation is already active");
        hostFailure = null; check(operation());
    }
    async function readCall(operation) {
        hostFailure = null;
        check(asynchronous ? await asynchronous.run(operation) : operation());
    }
    function config(values) {
        values ??= defaults;
        if (!Array.isArray(values) || values.length !== 7) throw new TypeError("Seven ZIP limits required");
        const pointer = workspace(64);
        const view = new DataView(memory());
        values.forEach((value, i) => view.setBigUint64(pointer + i * 8, BigInt(integer(value, defaults[i])), true));
        view.setBigUint64(pointer + 56, 0n, true);
        return pointer;
    }
    function readName(handle, index, length, safe) {
        integer(length, defaults[1]);
        const pointer = workspace(length);
        call(() => api.nk_zip_entry_name(handle, BigInt(index), safe ? 1 : 0, pointer, BigInt(length)));
        return decoder.decode(new Uint8Array(memory(), pointer, length));
    }
    return Object.freeze({
        async openBlob(id, size, limits) {
            integer(id, 0xffffffff); integer(size);
            const pointer = config(limits);
            await readCall(() => api.nk_zip_wasm_open_blob(id, BigInt(size), pointer, pointer + 56));
            return new DataView(memory()).getBigUint64(pointer + 56, true);
        },
        openOutput(id, limits) {
            integer(id, 0xffffffff); const pointer = config(limits);
            call(() => api.nk_zip_wasm_open_output(id, pointer, pointer + 56));
            return new DataView(memory()).getBigUint64(pointer + 56, true);
        },
        entries(handle) {
            let pointer = workspace(8);
            call(() => api.nk_zip_entry_count(handle, pointer));
            const count = integer(Number(new DataView(memory()).getBigUint64(pointer, true)), defaults[0]);
            return Object.freeze(Array.from({length: count}, (_, index) => {
                pointer = workspace(40);
                call(() => api.nk_zip_entry_info_get(handle, BigInt(index), pointer));
                const view = new DataView(memory());
                const size = integer(Number(view.getBigUint64(pointer, true)));
                const compressedSize = integer(Number(view.getBigUint64(pointer + 8, true)));
                const crc32 = view.getUint32(pointer + 16, true), compression = view.getUint32(pointer + 20, true);
                const flags = view.getUint32(pointer + 24, true);
                const nameBytes = view.getUint32(pointer + 28, true), safeBytes = view.getUint32(pointer + 32, true);
                if (view.getUint32(pointer + 36, true) || flags > 15) throw new Error("Invalid ZIP entry metadata");
                return Object.freeze({index, size, compressedSize, crc32, compression,
                    kind: flags & 2 ? "symlink" : flags & 1 ? "directory" : "file", encrypted: !!(flags & 4),
                    name: readName(handle, index, nameBytes, false),
                    safeName: flags & 8 ? readName(handle, index, safeBytes, true) : null});
            }));
        },
        openEntry(handle, index) {
            const pointer = workspace(8); integer(index, defaults[0]);
            call(() => api.nk_zip_entry_open(handle, BigInt(index), pointer));
            return new DataView(memory()).getBigUint64(pointer, true);
        },
        async readEntry(handle, maximum = 65536) {
            integer(maximum, 65536);
            if (!maximum) throw new RangeError("A ZIP read requires a nonempty buffer");
            const pointer = workspace(65544);
            await readCall(() => api.nk_zip_stream_read(handle, pointer, BigInt(maximum), pointer + 65536, pointer + 65540));
            const view = new DataView(memory());
            const count = view.getUint32(pointer + 65536, true), verified = view.getUint32(pointer + 65540, true);
            if (count > maximum || verified > 1 || (count === 0 && verified !== 1)) throw new Error("Invalid ZIP read result");
            return {bytes: new Uint8Array(memory(), pointer, count).slice(), verified: verified === 1};
        },
        start(handle, name, kind = 1) {
            const bytes = utf8(name); integer(bytes.length, defaults[1]); integer(kind, 2);
            const pointer = workspace(bytes.length);
            new Uint8Array(memory(), pointer, bytes.length).set(bytes);
            call(() => api.nk_zip_writer_start(handle, pointer, BigInt(bytes.length), kind));
        },
        write(handle, bytes) {
            if (!(bytes instanceof Uint8Array)) throw new TypeError("ZIP writes require Uint8Array");
            integer(bytes.length, 65536);
            const pointer = workspace(bytes.length);
            new Uint8Array(memory(), pointer, bytes.length).set(bytes);
            call(() => api.nk_zip_writer_write(handle, pointer, BigInt(bytes.length)));
        },
        finish(handle) { call(() => api.nk_zip_writer_finish(handle)); },
        closeReader(handle) { call(() => api.nk_zip_reader_destroy(handle)); },
        closeEntry(handle) { call(() => api.nk_zip_stream_destroy(handle)); },
        closeOutput(handle) { call(() => api.nk_zip_writer_destroy(handle)); },
    });
}

// Asyncify's stack is a separately reserved memory region. Rust's allocator grows
// beyond it; no module export or workspace may be used while a read is suspended.
function asyncCalls(api) {
    const stack = api.memory.grow(17) * 65536;
    let active = false, pending = null, value = 0;
    return {
        busy: () => active,
        rewinding: () => api.asyncify_get_state() === 2,
        restore() { api.asyncify_stop_rewind(); pending = null; return value; },
        suspend(promise) {
            if (!active || pending) throw new Error("Invalid ZIP async read state");
            pending = promise;
            const view = new DataView(api.memory.buffer);
            view.setUint32(stack, stack + 8, true); view.setUint32(stack + 4, stack + 17 * 65536, true);
            api.asyncify_start_unwind(stack); return 0;
        },
        async run(operation) {
            if (active) throw new Error("ZIP read operation is already active");
            active = true;
            try {
                let status = operation();
                while (api.asyncify_get_state() === 1) {
                    api.asyncify_stop_unwind(); value = await pending;
                    api.asyncify_start_rewind(stack); status = operation();
                }
                if (api.asyncify_get_state() !== 0) throw new Error("ZIP async read did not finish");
                return status;
            } finally { active = false; }
        },
    };
}
