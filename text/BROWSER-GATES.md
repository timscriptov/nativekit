# Fresh browser text runtime gate

Run `:text:verifyTextBrowserRuntime -PtextBrowserTests=true` with `CHROME_BIN`
pointing to the installed Chrome/Chromium executable and the SDK Wasm target
selected. Root owns compilation and execution. This source change has not run
Gradle, Cargo, Wasm compilation, or Chrome.

The dependency chain is `buildTextBrowserResources` -> `wasmResourcesJar` ->
`stageTextBrowserRuntimeResources` -> `wasmJsBrowserTest` ->
`verifyTextBrowserRuntime`. The artifact task is `:text:wasmResourcesJar`, with
classifier `wasm-resources`; there is no `textWasmResourcesJar` task. It uses
SDK sources and Cargo.lock, never a published runtime archive. The shared
producer requires Rust 1.93.1, the wasm32-unknown-unknown target, and Binaryen
134.a. Existing source-build overrides are `nativekit.cargo`, `nativekit.rustc`,
`nativekit.wasmOpt`, and `nativekit.textCargoTargetDir`; `--offline` is forwarded
to the producer. No new application API or producer override was introduced.

Paths are relative to the module build directory (which the root build may
relocate):

- Producer: `wasm-resources/nativekit/text/`.
- JAR: the `wasmResourcesJar.archiveFile` output.
- Served stage: `runtime-conformance-assets/nativekit/text/`.
- Report: `test-results/wasmJsBrowserTest/TEST-*.xml`.

The gate compares bounded Wasm/modules/manifest/lock/export bytes from the JAR,
producer directory, and served stage. It checks build.json source inventories
against this checkout's native inputs, JavaScript modules, and build recipes.
Chrome independently fetches and hashes those assets and both test fonts, then
checks real Wasm imports/exports, including attributed layout and attachment
queries. Every public runtime case first waits for this proof. The Wasm limit
is 8MiB, matching the SDK loader; modules/manifest/lock are each limited to 1MiB,
export text to 64KiB, and each font to 32MiB. Missing, changed, or old assets fail
before an engine is created. Empty, skipped, filtered, cached or stale reports
do not satisfy the verification wrapper.

All seven `WasmTextRuntimeTest` cases are required: freshSourceAssets, ownership,
visualMovement, attributedAttachments, shaping, creationFailure, siblingEngines.
They exercise the public TextRuntime/TextEngine API against actual Rust Wasm:
UTF16/grapheme/ZWJ boundaries, RTL carets, wrapped movement/selections, owned
raster/glyph copies, attributed font runs and attachment advances before wrap,
invalid options, factory/engine/layout ownership and independent instances.
They do not establish OS IME or screen-reader behavior.

Related integration coverage is outside this module's ownership:

- `:platform:wasmJsBrowserTest -PbrowserHostTests=true` stages this source-built
  text JAR with renderer/image resources. BrowserWindowTest exercises rendered
  fonts, Unicode text input and synthetic composition start/input/end events
  through the real SDK browser host, plus resize/startup/cancellation/close.
- `:ui:linuxX64Test -PtextTests=true` includes ShapedEditorRuntimeTest for
  real-engine extended-grapheme deletion, shaped raster equality, inline emoji
  attachment placement and clipped/scrolled bidi accessibility rectangles.
- Those shaped editor/accessibility scenarios are native-only today. Existing
  browser host cases do not assert shaped bidi editing geometry, DOM
  accessibility grapheme bounds/actions, or actual OS IME/screen-reader output.
  The text gate must not be reported as completion of those browser UI checks.
