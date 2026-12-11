import test from "node:test";
import assert from "node:assert/strict";
import {readFileSync} from "node:fs";
import {join} from "node:path";
import {createTextEngine} from "../wasmJsMain/resources/nativekit/text/nativekit-text-engine.mjs";

const module = await WebAssembly.compile(readFileSync(process.env.NATIVEKIT_TEXT_WASM));
assert.deepEqual(WebAssembly.Module.imports(module), [], "The CPU text engine needs no browser or Node imports");
const font = name => new Uint8Array(readFileSync(join(process.env.NATIVEKIT_FONT_DIRECTORY, name)));
const fonts = [font("Inter.ttf"), font("NotoSansArabic.ttf")];
const bytes = value => new TextEncoder().encode(value);
const style = [16, 20, 1, 0, 400, 0, 0];
function engine() {
    const value = createTextEngine(module, "ru");
    try { for (const font of fonts) value.addFont(font); return value; }
    catch (error) { value.close(); throw error; }
}
const layout = (engine, text, options = style, family = "sans") => engine.layout(bytes(text), bytes(family), options);

test("the actual Rust text ABI shapes graphemes, UTF-16 carets and Arabic in Wasm", () => {
    const value = engine();
    try {
        const {handle, metrics} = layout(value, "a😀e\u0301👨‍👩‍👧‍👦b", [16, 20, 2, 0, 400, 0, 0]);
        assert.deepEqual([...value.boundaries(handle)], [0, 1, 3, 5, 16, 17]);
        assert.equal(metrics.utf16Length, 17); assert.ok(metrics.glyphCount > 0);
        assert.equal(value.caret(handle, 2, 0).offset, 1); assert.equal(value.caret(handle, 2, 1).offset, 3);
        assert.ok([...value.boundaries(handle)].includes(value.hit(handle, 25, 10).offset));
        const glyphs = value.glyphs(handle);
        assert.equal(glyphs.integers.length, metrics.glyphCount * 4);
        assert.equal(glyphs.positions.length, metrics.glyphCount * 2);
        const token = BigInt(glyphs.integers[0] >>> 0) | (BigInt(glyphs.integers[1] >>> 0) << 32n);
        const glyph = value.glyph(token);
        assert.ok(glyph.bytes.length > 0);
        assert.equal(glyph.bytes.length, glyph.width * glyph.height * (glyph.format ? 4 : 1));
        const raster = value.raster(handle, 0x8064c832, 4);
        assert.equal(raster.bytes.length, raster.width * raster.height * 4);
        assert.ok(raster.bytes.some((byte, i) => i % 4 === 3 && byte > 0 && byte <= 128));
        value.release(handle);
        const arabic = layout(value, "لا", style, "Noto Sans Arabic");
        assert.ok(value.caret(arabic.handle, 0, 1).x > value.caret(arabic.handle, 2, 1).x);
        value.release(arabic.handle);
    } finally { value.close(); value.close(); }
});

test("Wasm text pixels and records are owned copies and instances remain independent", () => {
    const first = engine(), second = engine();
    try {
        const a = layout(first, "owned"), b = layout(second, "independent");
        const raster = first.raster(a.handle, 0xff000000, 0), saved = raster.bytes.slice();
        const glyphs = first.glyphs(a.handle), savedRecords = glyphs.integers.slice();
        first.raster(a.handle, 0xff00ff00, 4); first.boundaries(a.handle);
        assert.deepEqual(raster.bytes, saved); assert.deepEqual(glyphs.integers, savedRecords);
        first.close();
        assert.throws(() => first.caret(a.handle, 0, 1), error => error.status === -2);
        assert.ok(second.raster(b.handle, 0xff000000, 0).bytes.length > 0);
        second.release(b.handle);
    } finally { first.close(); second.close(); }
});

test("invalid text operations return statuses without poisoning the engine", () => {
    const value = engine();
    try {
        assert.throws(() => layout(value, "invalid", [NaN, 20, 1, 0, 400, 0, 0]), error => error.status === -6);
        const text = layout(value, "valid");
        assert.throws(() => value.addFont(fonts[0]), error => error.status === -6);
        value.release(text.handle);
        assert.throws(() => value.boundaries(text.handle), error => error.status === -2);
        value.addFont(fonts[0]);
        const next = layout(value, "recovered"); value.release(next.handle);
    } finally { value.close(); }
});

test("wrapped text keeps selections and carets on owned UTF-16 boundaries", () => {
    const value = engine();
    try {
        const text = "one two three\nשלום e\u0301", wrapped = layout(value, text, [18, 24, 1, 65, 400, 0, 1]);
        assert.ok(wrapped.metrics.lineCount > 1);
        const boundaries = value.boundaries(wrapped.handle);
        for (let offset = 0; offset <= text.length; offset++) {
            assert.ok(boundaries.includes(value.caret(wrapped.handle, offset, 0).offset));
            assert.ok(boundaries.includes(value.caret(wrapped.handle, offset, 1).offset));
        }
        const rects = value.selection(wrapped.handle, 0, text.length);
        assert.ok(rects.length >= 4); assert.equal(rects.length % 4, 0);
        assert.ok([...rects].every(Number.isFinite)); value.release(wrapped.handle);
    } finally { value.close(); }
});

test("attributed runs and inline ZWJ objects preserve source offsets and wrap with their exact advance", () => {
    const value=engine();
    try {
        const source="a👨‍👩‍👧‍👦b",options=bytes(JSON.stringify({fontRuns:[{start:0,end:1,italic:true}],attachments:[{start:1,end:12,width:34,height:27}]}));
        const shaped=value.layout(bytes(source),bytes("sans"),[16,20,1,40,400,0,1],options);
        assert.deepEqual([...value.boundaries(shaped.handle)],[0,1,12,13]);
        const objects=value.attachments(shaped.handle);
        assert.deepEqual([...objects.integers],[0,1,12]);assert.ok(Math.abs(objects.positions[2]-34)<0.01);
        assert.ok(shaped.metrics.lineCount>1);assert.ok(value.caret(shaped.handle,1,1).height>=27);
        assert.throws(()=>value.layout(bytes("a\u0301"),bytes("sans"),style,bytes(JSON.stringify({fontRuns:[{start:1,end:2,italic:true}]}))),error=>error.status===-6);
        value.release(shaped.handle);
    } finally {value.close();}
});
