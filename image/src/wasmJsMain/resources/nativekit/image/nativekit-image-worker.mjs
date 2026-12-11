let wasm, handle = 0, width = 0, height = 0;
const alloc = size => {
  if (!Number.isSafeInteger(size) || size <= 0 || size > 268435456) throw new Error('Image allocation limit exceeded');
  const p = wasm.nk_image_alloc(size) >>> 0;
  if (!p) throw new Error('Image allocation failed');
  return p;
};
const free = (p, size) => { if (p && wasm.nk_image_free(p, size) !== 0) throw new Error('Image allocation release failed'); };
function errorText() {
  const size = Math.min(4096, Number(wasm.nk_image_copy_error(0, 0)));
  const p = alloc(Math.max(size, 1));
  try { wasm.nk_image_copy_error(p, size); return new TextDecoder().decode(new Uint8Array(wasm.memory.buffer, p, Math.max(0, size - 1))); }
  finally { free(p, Math.max(size, 1)); }
}
function check(status) { if (status < 0) throw new Error(errorText()); return status; }
function bufferAt(ptr, size) { return new Uint8Array(wasm.memory.buffer, ptr, size); }
async function open(buffer, limits) {
  const response = await fetch(new URL('./nativekit-image.wasm', import.meta.url));
  if (!response.ok) throw new Error('Cannot fetch image decoder');
  ({instance: {exports: wasm}} = await WebAssembly.instantiate(await response.arrayBuffer(), {}));
  if (wasm.nk_image_abi_version() !== 1) throw new Error('Unsupported image ABI');
  let input = 0, settings = 0, output = 0, info = 0;
  try {
    input = alloc(buffer.byteLength); settings = alloc(32); output = alloc(4); info = alloc(16);
    bufferAt(input, buffer.byteLength).set(new Uint8Array(buffer));
    let view = new DataView(wasm.memory.buffer);
    view.setBigUint64(settings, BigInt(limits[0]), true); view.setBigUint64(settings + 8, BigInt(limits[1]), true);
    view.setUint32(settings + 16, limits[2], true); view.setUint32(settings + 20, limits[3], true); view.setUint32(settings + 24, limits[4], true);
    check(wasm.nk_image_open(input, buffer.byteLength, settings, output));
    view = new DataView(wasm.memory.buffer); handle = view.getUint32(output, true);
    check(wasm.nk_image_get_info(handle, info));
    view = new DataView(wasm.memory.buffer); width = view.getUint32(info, true); height = view.getUint32(info + 4, true);
    return {canReset: typeof wasm.nk_image_decoder_reset === 'function', width, height, animated: view.getUint32(info + 8, true), format: view.getUint32(info + 12, true)};
  } catch (error) {
    if (handle) { wasm.nk_image_close(handle); handle = 0; }
    throw error;
  } finally { free(info, 16); free(output, 4); free(settings, 32); free(input, buffer.byteLength); }
}
function next() {
  const size = width * height * 4;
  if (!Number.isSafeInteger(size) || size <= 0 || size > 0x7fffffff) throw new Error('Invalid image dimensions');
  let pixels = 0, duration = 0;
  try {
    pixels = alloc(size); duration = alloc(4);
    const status = check(wasm.nk_image_frame(handle, pixels, size, duration));
    if (status === 1) return {done: true};
    const ms = new DataView(wasm.memory.buffer).getUint32(duration, true);
    return {done: false, duration: ms, bytes: bufferAt(pixels, size).slice().buffer};
  } finally { free(duration, 4); free(pixels, size); }
}
self.onmessage = async ({data}) => {
  try {
    let result;
    if (data.kind === 'open') result = await open(data.buffer, data.limits);
    else if (data.kind === 'next') result = next();
    else if (data.kind === 'reset') { if (typeof wasm.nk_image_decoder_reset !== 'function') throw new Error('Image decoder reset is unavailable'); check(wasm.nk_image_decoder_reset(handle)); result = {}; }
    else if (data.kind === 'close') { if (handle) check(wasm.nk_image_close(handle)); handle = 0; result = {}; }
    else throw new Error('Unknown image operation');
    self.postMessage({id: data.id, ...result}, result.bytes ? [result.bytes] : []);
  } catch (error) { self.postMessage({id: data.id, error: String(error?.message || error)}); }
};
