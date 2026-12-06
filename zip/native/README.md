# Browser kernel

Build with Rust 1.93.1 and the `wasm32-unknown-unknown` target. The browser
adapter uses wasm-bindgen 0.2.130 and Binaryen 134.a (`wasm-opt` reports 134).
The generated binding closures must remain local to each engine instance.

```sh
CARGO_TARGET_WASM32_UNKNOWN_UNKNOWN_RUSTFLAGS="-C link-arg=--max-memory=268435456 -C link-arg=-zstack-size=1048576" \
  cargo rustc --locked --manifest-path zip/native/Cargo.toml --release \
    --lib --crate-type cdylib --target wasm32-unknown-unknown
wasm-bindgen --target bundler --no-typescript --out-name nativekit-zip \
  --out-dir build/zip-wasm target/wasm32-unknown-unknown/release/nativekit_zip.wasm
node zip/native/package-bindings.mjs build/zip-wasm/nativekit-zip_bg.js \
  build/zip-wasm/nativekit-zip-bindings.mjs
BINARYEN_CORES=1 wasm-opt build/zip-wasm/nativekit-zip_bg.wasm -O2 --asyncify \
  --pass-arg=asyncify-imports@nativekit_zip_host.read_blob \
  --mvp-features --enable-reference-types --enable-multivalue \
  --enable-bulk-memory --enable-sign-ext --enable-mutable-globals \
  -o build/zip-wasm/nativekit-zip.wasm
```

Use the actual Cargo target directory in the wasm-bindgen input path. Package
the final Wasm binary, generated bindings and the three runtime modules from
`src/wasmJsMain/resources/nativekit/zip` together, with their dependency notices.
Run the engine tests with `NATIVEKIT_ZIP_WASM` and `NATIVEKIT_ZIP_BINDINGS` set
to the resulting absolute paths.

Asyncify must instrument indirect calls: the parser invokes its source through
C function pointers. The adapter reserves a separate stack before allocating
the first workspace, serializes calls while suspended, and rewinds through the
same export after the asynchronous range settles. No shared-memory HTTP headers
are needed. The memory maximum is 256 MiB.
