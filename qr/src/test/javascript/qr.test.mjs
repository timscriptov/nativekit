import assert from "node:assert/strict";
import test from "node:test";

const moduleUrl = process.env.NATIVEKIT_QR_MODULE;
assert.ok(moduleUrl, "Set NATIVEKIT_QR_MODULE to the built QR module");
const {openQr, loadQrRuntime} = await import(moduleUrl);
const textBytes = text => new Int8Array(new TextEncoder().encode(text));
function raster(code, scale = 5) {
    assert.equal(code.status, 0, code.message);
    const edge = (code.size + 8) * scale;
    const pixels = new Int8Array(edge * edge).fill(-1);
    for (let y = 0; y < code.size; y++) for (let x = 0; x < code.size; x++) if (code.modules[y * code.size + x]) {
        for (let row = 0; row < scale; row++) pixels.fill(0, ((y + 4) * scale + row) * edge + (x + 4) * scale,
            ((y + 4) * scale + row) * edge + (x + 5) * scale);
    }
    return {edge, pixels};
}

test("real Rust/Wasm encodes UTF-8 and reads typed image buffers", async () => {
    const codec = await openQr();
    try {
        const bytes = textBytes("Привет, QR 🌍");
        const image = raster(codec.encode(bytes, 0, 1));
        const result = codec.decode(image.edge, image.edge, image.edge, 1, image.pixels);
        assert.equal(result.status, 0, result.message);
        assert.equal(result.values.length, 1);
        assert.deepEqual(result.values[0].payload, bytes);
        assert.equal(result.values[0].corners.length, 8);
    } finally { assert.equal(codec.close().status, 0); }
});

test("memory growth and later calls cannot invalidate owned arrays", async () => {
    const codec = await openQr();
    try {
        const code = codec.encode(textBytes("saved"), 0, 1);
        const modules = code.modules.slice();
        const small = raster(code);
        const saved = codec.decode(small.edge, small.edge, small.edge, 1, small.pixels).values[0].payload;
        const binary = Int8Array.from({length: 2000}, (_, i) => i % 251);
        const large = raster(codec.encode(binary, 1, 1), 6);
        const result = codec.decode(large.edge, large.edge, large.edge, 1, large.pixels);
        assert.equal(result.status, 0, result.message);
        assert.deepEqual(result.values[0].payload, binary);
        assert.deepEqual(code.modules, modules);
        assert.deepEqual(saved, textBytes("saved"));
    } finally { codec.close(); }
});

test("compiled factories create separate decoder instances and close is terminal", async () => {
    const runtime = await loadQrRuntime();
    const first = runtime.createCodec(), second = runtime.createCodec();
    try {
        first.close();
        assert.equal(first.close().status, 0);
        assert.throws(() => first.encode(textBytes("closed"), 0, 1), /closed/);
        const image = raster(second.encode(textBytes("alive"), 0, 1));
        const result = second.decode(image.edge, image.edge, image.edge, 1, image.pixels);
        assert.equal(result.status, 0, result.message);
        assert.deepEqual(result.values[0].payload, textBytes("alive"));
        assert.throws(() => second.decode(1, 2, Number.MAX_SAFE_INTEGER, 4, new Int8Array(8)), /image length/);
    } finally { first.close(); second.close(); }
});
