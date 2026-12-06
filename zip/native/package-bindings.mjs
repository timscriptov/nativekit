// Give the generated wasm-bindgen closures one owner per ZIP instance.
import {readFileSync, writeFileSync} from "node:fs";
const [input, output] = process.argv.slice(2);
if (!input || !output) throw new Error("usage: package-bindings.mjs input_bg.js output.mjs");
const source = readFileSync(input, "utf8");
const exports = [...source.matchAll(/^export function ([A-Za-z0-9_$]+)\(/gm)].map(value => value[1]);
if (!exports.includes("__wbg_set_wasm")) throw new Error("Missing wasm-bindgen instance binding");
if (/^export (?!function )/m.test(source)) throw new Error("Unsupported wasm-bindgen export");
const imports = exports.filter(name => name !== "__wbg_set_wasm");
const body = source.replace(/^export /gm, "");
writeFileSync(output, "// Generated with wasm-bindgen; instance-local memory views.\n" +
    "export function createZipBindings() {\n" + body +
    "\nreturn {imports: {" + imports.join(", ") + "}, bind: __wbg_set_wasm};\n}\n");
