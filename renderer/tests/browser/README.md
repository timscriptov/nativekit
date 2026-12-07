# Browser renderer verification

The suite exercises the real Rust/Wasm renderer through WebGPU and WebGL2.
It checks GPU pixels, canvas presentation through a Chrome screenshot, shared
glass passes, image and glyph uploads, clipping, scaled viewports, rejected
frames, concurrent snapshots, suspension, canvas ownership and context loss.

On Linux, use the repository's Rust toolchain, the `wasm32-unknown-unknown`
target, wasm-bindgen CLI **0.2.130**, Node.js 22+, Chrome, Python 3 and Pillow.
Set `WASM_BINDGEN` and `CHROME_BIN` if the executables are not on their default
paths. The test runner launches its own temporary Chrome profile with software
Vulkan flags. The WebGPU presentation check needs a display and `--headed`:
this also distinguishes a headless compositor failure from a renderer failure.

From the repository root:

```sh
renderer/build-wasm.sh
mkdir -p renderer/build/browser-tests
node renderer/tests/browser/run.mjs "$PWD/renderer/build/wasm" 5 \
  "$PWD/renderer/build/browser-tests/webgpu.json" --headed
node renderer/tests/browser/run.mjs "$PWD/renderer/build/wasm" 4 \
  "$PWD/renderer/build/browser-tests/webgl.json"
node renderer/tests/browser/run.mjs "$PWD/renderer/build/wasm" 0 \
  "$PWD/renderer/build/browser-tests/fallback.json" --without-webgpu
```

Backend IDs are `0` (automatic), `4` (WebGL2) and `5` (WebGPU). The final run
hides `navigator.gpu` before loading the renderer and verifies automatic
fallback to a real WebGL2 device. It also checks that an explicit WebGPU request
fails without taking ownership of the canvas. JSON results and presentation
PNGs are written beside each other. These are software GPU checks; they do not
verify physical devices or other browsers.

The generated JavaScript/Wasm binding is SDK infrastructure. The typed
`WgpuContext.open()` factory and `readSnapshot()` are implemented by `rhi`; its
conformance suite runs the same Kotlin scenarios on Native and Wasm. Browser
tests also delay real GPU operations to verify late-open cleanup and individual
readback cancellation. Run those with `-PwgpuRuntimeTests=true` and
`NATIVEKIT_WGPU_TEST_ASSETS` pointing to the generated binding, Wasm and
`rhi/src/wasmJsMain/resources/nativekit/renderer/nativekit-renderer.mjs` in one
directory. The browser window host and resource distribution remain in progress.
