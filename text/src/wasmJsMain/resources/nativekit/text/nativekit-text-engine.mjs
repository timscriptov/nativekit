const encoder = new TextEncoder(), decoder = new TextDecoder("utf-8", {fatal: true});
const MAX_WORKSPACE = 64 * 1024 * 1024 + 65536;
const align8 = value => Math.ceil(value / 8) * 8;

export class TextKernelError extends Error {
    constructor(status, message) { super(message); this.name = "TextKernelError"; this.status = status; }
}
function integer(value, maximum) {
    if (!Number.isSafeInteger(value) || value < 0 || value > maximum) throw new TextKernelError(-6, "Invalid text integer");
    return value;
}
function input(bytes, maximum) {
    if (!(bytes instanceof Uint8Array || bytes instanceof Int8Array)) throw new TextKernelError(-6, "Text bytes required");
    integer(bytes.byteLength, maximum);
    return new Uint8Array(bytes.buffer, bytes.byteOffset, bytes.byteLength);
}

/** No borrowed memory or global engine state crosses an instance boundary. */
export function createTextEngine(module, locale = "en") {
    const instance = new WebAssembly.Instance(module, {}), api = instance.exports;
    if (api.nk_text_abi_version() !== 1) throw new TextKernelError(-1, "Unsupported text ABI");
    let context = 0n, closed = false, failed = false;
    const view = () => new DataView(api.memory.buffer);
    function alive() {
        if (closed) throw new TextKernelError(-2, "Text engine is closed");
        if (failed) throw new TextKernelError(-1, "Text engine failed");
    }
    function workspace(bytes) {
        alive(); integer(bytes, MAX_WORKSPACE);
        const pointer = invoke(() => api.nk_text_wasm_buffer(bytes)) >>> 0;
        if (!pointer) throw new TextKernelError(-1, "Cannot allocate text workspace");
        return pointer;
    }
    function invoke(operation) {
        alive();
        try { return operation(); }
        catch (error) {
            // A wasm panic aborts without releasing Rust locks. Never re-enter it.
            failed = true; throw new TextKernelError(-1, String(error.message ?? error));
        }
    }
    function call(operation) {
        const status = invoke(operation);
        if (status === 0) return;
        const first = api.nk_text_last_error() >>> 0, bytes = new Uint8Array(api.memory.buffer);
        let end = first;
        while (end < bytes.length && end - first < 8192 && bytes[end]) end++;
        throw new TextKernelError(status, decoder.decode(bytes.subarray(first, end)));
    }
    function metadata(handle) {
        const pointer = workspace(24); call(() => api.nk_text_metrics(context, handle, pointer));
        const data = view();
        const result = {width: data.getFloat32(pointer, true), height: data.getFloat32(pointer + 4, true),
            lineCount: integer(data.getUint32(pointer + 8, true), 4096),
            glyphCount: integer(data.getUint32(pointer + 12, true), 100000),
            utf16Length: integer(data.getUint32(pointer + 16, true), 65536),
            boundaryCount: integer(data.getUint32(pointer + 20, true), 65537)};
        if (![result.width, result.height].every(value => Number.isFinite(value) && value >= 0)) throw new TextKernelError(-1, "Invalid text metrics");
        return result;
    }
    function records(handle, count, stride, operation) {
        const bytes = count * stride, pointer = workspace(bytes + 4);
        call(() => operation(handle, pointer, count, pointer + bytes));
        if (view().getUint32(pointer + bytes, true) !== count) throw new TextKernelError(-1, "Invalid text record count");
        return pointer;
    }
    function caret(operation) {
        const pointer = workspace(20); call(() => operation(pointer)); const data = view();
        return {offset: data.getUint32(pointer, true), affinity: data.getUint32(pointer + 4, true),
            x: data.getFloat32(pointer + 8, true), y: data.getFloat32(pointer + 12, true), height: data.getFloat32(pointer + 16, true)};
    }
    try {
        const bytes = encoder.encode(locale); integer(bytes.length, 64);
        const pointer = workspace(align8(bytes.length) + 8), out = pointer + align8(bytes.length);
        new Uint8Array(api.memory.buffer, pointer, bytes.length).set(bytes);
        call(() => api.nk_text_create(pointer, bytes.length, out)); context = view().getBigUint64(out, true);
        if (!context) throw new TextKernelError(-1, "Empty text engine handle");
    } catch (error) { closed = true; throw error; }
    return Object.freeze({
        addFont(bytes) {
            bytes = input(bytes, 32 * 1024 * 1024);
            const pointer = workspace(align8(bytes.length) + 4), out = pointer + align8(bytes.length);
            new Uint8Array(api.memory.buffer, pointer, bytes.length).set(bytes);
            call(() => api.nk_text_add_font(context, pointer, bytes.length, out));
        },
        layout(text, family, style, options = null) {
            text = input(text, 262144); family = input(family, 256);
            if (options !== null) {
                options = input(options, 262144);
                if (typeof api.nk_text_layout_options !== 'function' || typeof api.nk_text_attachments !== 'function') throw new TextKernelError(-7, 'Attributed/attachment text layout is unavailable');
            }
            const optionBytes = options?.length ?? 0;
            const offset = align8(text.length + family.length + optionBytes), pointer = workspace(offset + 40), format = pointer + offset, out = format + 32;
            let data = view();
            if (options !== null) new Uint8Array(api.memory.buffer, pointer + text.length + family.length, optionBytes).set(options);
            new Uint8Array(api.memory.buffer, pointer, text.length).set(text);
            new Uint8Array(api.memory.buffer, pointer + text.length, family.length).set(family);
            for (let i = 0; i < 4; i++) data.setFloat32(format + i * 4, style[i], true);
            for (let i = 4; i < 7; i++) data.setUint32(format + i * 4, style[i], true);
            data.setUint32(format + 28, 0, true);
            if (options === null) call(() => api.nk_text_layout(context, pointer, text.length, pointer + text.length, family.length, format, out));
            else call(() => api.nk_text_layout_options(context, pointer, text.length, pointer + text.length, family.length, format, pointer + text.length + family.length, optionBytes, out));
            const handle = view().getBigUint64(out, true);
            try { return {handle, metrics: metadata(handle)}; }
            catch (error) { if (!failed) call(() => api.nk_text_layout_destroy(context, handle)); throw error; }
        },
        attachments(handle) {
            if(typeof api.nk_text_attachments !== 'function')throw new TextKernelError(-7,'Text attachment query is unavailable');
            const query=workspace(4);call(()=>api.nk_text_attachments(context,handle,0,0,query));
            const count=integer(view().getUint32(query,true),2048);
            const pointer=records(handle,count,32,(id,out,capacity,written)=>api.nk_text_attachments(context,id,out,capacity,written));
            const data=view(),integers=new Int32Array(count*3),positions=new Float32Array(count*4);
            for(let i=0;i<count;i++){const at=pointer+i*32;
                for(let j=0;j<3;j++)integers[i*3+j]=data.getInt32(at+j*4,true);
                for(let j=0;j<4;j++)positions[i*4+j]=data.getFloat32(at+16+j*4,true);
            }return {integers,positions};
        },
        glyphs(handle) {
            const count = metadata(handle).glyphCount;
            const pointer = records(handle, count, 24, (id, out, capacity, written) => api.nk_text_glyphs(context, id, out, capacity, written));
            const data = view(), integers = new Int32Array(count * 4), positions = new Float32Array(count * 2);
            for (let i = 0; i < count; i++) {
                const at = pointer + i * 24;
                integers[i * 4] = data.getInt32(at, true); integers[i * 4 + 1] = data.getInt32(at + 4, true);
                positions[i * 2] = data.getFloat32(at + 8, true); positions[i * 2 + 1] = data.getFloat32(at + 12, true);
                integers[i * 4 + 2] = data.getInt32(at + 16, true); integers[i * 4 + 3] = data.getInt32(at + 20, true);
            }
            return {integers, positions};
        },
        boundaries(handle) {
            const count = metadata(handle).boundaryCount;
            const pointer = records(handle, count, 4, (id, out, capacity, written) => api.nk_text_boundaries(context, id, out, capacity, written));
            return new Int32Array(api.memory.buffer, pointer, count).slice();
        },
        caret(handle, offset, affinity) { return caret(out => api.nk_text_caret(context, handle, integer(offset, 0xffffffff), integer(affinity, 1), out)); },
        hit(handle, x, y) { return caret(out => api.nk_text_hit(context, handle, x, y, out)); },
        selection(handle, start, end) {
            const pointer = workspace(4);
            call(() => api.nk_text_selection(context, handle, integer(start, 0xffffffff), integer(end, 0xffffffff), 0, 0, pointer));
            const count = integer(view().getUint32(pointer, true), 100000);
            const out = records(handle, count, 16, (id, data, capacity, written) => api.nk_text_selection(context, id, start, end, data, capacity, written));
            return new Float32Array(api.memory.buffer, out, count * 4).slice();
        },
        glyph(token) {
            let pointer = workspace(24); call(() => api.nk_text_glyph(context, token, pointer, 0, 0));
            let data = view(); const count = integer(data.getUint32(pointer + 20, true), 32 * 1024 * 1024);
            pointer = workspace(24 + count);
            call(() => api.nk_text_glyph(context, token, pointer, count ? pointer + 24 : 0, count)); data = view();
            return {width: data.getUint32(pointer, true), height: data.getUint32(pointer + 4, true),
                left: data.getInt32(pointer + 8, true), top: data.getInt32(pointer + 12, true), format: data.getUint32(pointer + 16, true),
                bytes: new Uint8Array(api.memory.buffer, pointer + 24, count).slice()};
        },
        raster(handle, color, padding) {
            integer(padding, 0xffffffff);
            let pointer = workspace(24); call(() => api.nk_text_raster(context, handle, color >>> 0, padding, pointer, 0, 0));
            const count = integer(view().getUint32(pointer + 16, true), 64 * 1024 * 1024);
            pointer = workspace(24 + count);
            call(() => api.nk_text_raster(context, handle, color >>> 0, padding, pointer, pointer + 24, count));
            const data = view();
            return {width: data.getUint32(pointer, true), height: data.getUint32(pointer + 4, true),
                left: data.getInt32(pointer + 8, true), top: data.getInt32(pointer + 12, true),
                bytes: new Uint8Array(api.memory.buffer, pointer + 24, count).slice()};
        },
        release(handle) { call(() => api.nk_text_layout_destroy(context, handle)); },
        close() {
            if (closed) return;
            try { if (!failed) call(() => api.nk_text_destroy(context)); }
            finally { closed = true; context = 0n; }
        },
    });
}
