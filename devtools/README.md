# Devtools

This opt-in module inspects a local `UiScene`; it sends no telemetry. `SceneInspector` captures a
bounded placement tree, queued invalidation observations and optional SDK graphics-cache accounting.
It does not capture node text, values, callbacks or password contents. Events are explicit known
causes, not a complete explanation of every internal invalidation. Drain and inspect only between
scene operations on the owning UI dispatcher. `InspectorPanel` renders a supplied snapshot in a
separate UI and `drawSelection` draws its selected clipped bounds on an SDK canvas.

## Observe SDK host frames

Use one `FrameProfiler` per scene/UI owner. Common application code can access the SDK scene through
`ApplicationWindow.scene` in `NativeKitApplication.create`:

```kotlin
val profiler = FrameProfiler(maximumFrames = 240)
val observation = profiler.observe(window.scene, onFailure = { error ->
    // Handle a local diagnostics failure on the UI owner thread.
})
// Read between host operations, on the same UI owner thread:
val frames = profiler.hostSnapshot()
// Explicitly stop observation while the scene remains open, or close the profiler with its owner:
observation.close()
profiler.close()
```

This path never invokes prepare/draw or schedules frames. SDK hosts place their existing
prepare/accessibility/draw/present sequence inside `scene.withHostFrame { ... }`; the scene emits
phase boundaries automatically. A frame's nested `withHostFrame` on that same scene joins the outer
cycle and each supplied block executes exactly once, including nullable results. Internal scene
preparation from draw is attributed to the outer draw interval. Hosts that omit this boundary are
not observed; creating a profiler alone does not wrap an arbitrary application loop.

`observe` optionally accepts `graphics = { device as? GraphicsDiagnostics }`. The provider is
resolved once at successful frame completion, so it can return a replacement device after GPU
recovery. Unsupported cache accounting stays null. The callback/provider live only for that
registration: explicit detach, profiler close, an observer failure, or even idle scene close release
them. Closing a profiler detaches all its registrations and cancels in-flight observations; it never
closes a borrowed scene/device. At most sixteen attachments and one unfinished frame may belong to a
profiler. Close/detach handles are idempotent and all operations use the scene's owning UI thread.

| Observation | Meaning |
| --- | --- |
| `timings.prepareNanos` | Sum of synchronous outer prepare intervals in this host frame. |
| `timings.drawNanos` | Sum of synchronous outer draw/submission intervals. |
| `hostNanos` | Whole monotonic host interval, including accessibility, gaps and synchronous present. |
| `drawn` | Whether an outer draw completed; idle and skipped-draw frames remain explicit. |
| Composition/layout/draw deltas | Actual scene counter changes during the frame; no extra scene work is driven. |
| `graphics` | Optional retained SDK cache accounting, captured with the same completed observation. |

Timings include scheduling/GC pauses inside their intervals. They are neither thread CPU utilization
nor asynchronous GPU execution/completion time. A completed sample means the synchronous host block
returned, not that GPU work completed successfully. Wgpu cache accounting covers retained CPU atlas
bytes and logical RGBA image-cache bytes, not physical VRAM or total process memory.

The ring holds 1–4096 frames. `hostSnapshot()` returns correlated cache/timing observations; existing
`snapshot()` stays timing-only. If host prepare, draw, accessibility or present throws/cancels, the
incomplete sample is discarded and that original throwable propagates unchanged; the healthy
registration can observe the next frame. Notification/provider failures instead remove only their
own registration and call its original `onFailure`. Throwing failure reporters are isolated too.

## Manual frame boundaries and preview

For hosts integrating split operations explicitly, `beginFrame(scene, graphicsCapability)` returns
a session. Call `prepare { ... }` once, optionally `draw { ... }` once, and `finish()` after successful
synchronous presentation, with session `close()` in `finally`. A failed/incomplete/abandoned session
releases its references without publishing a sample. The existing frame-driving
`frame(scene, canvas, width, height, elapsedSeconds)` remains available, including its positional
fifth Float. An overload accepts `UiInsets` before elapsed time. These manual APIs should not be
combined with observation by the same profiler during an active host frame.

`PreviewHarness` owns a scene, lifecycle and saved-state registry and exposes deterministic frame
time, semantics, actions, pointer input and bounded waits. Its default text-width model is explicitly
approximate; pass a `TextEngineUiTextMeasurer` using SDK fonts when exact text geometry matters.
`RecordingCanvas` records bounded drawing commands, not pixels or shaped-glyph output. Pass a real
SDK `UiCanvas` to `frame` for the host renderer. Call `closeAndJoin` before shutting down the host UI
dispatcher so scene effects and native surface cleanup can finish.

## Ordinary composable previews and inspector panels

`PreviewHarness.create` accepts ordinary `@Composable () -> Unit` content, just like SDK windows.
Extracted composables have no `UiScope` receiver:

```kotlin
@Composable
fun CounterPreview() {
    var count by remember { mutableStateOf(0) }
    Button(onClick = { count++ }) { Text("Count $count") }
}

val preview = PreviewHarness.create(uiScope, 320f, 240f) { CounterPreview() }
try {
    preview.frame()
    // Inspect bounded commands/semantics or use the ordinary input helpers.
} finally {
    preview.closeAndJoin()
}
```

Import ordinary widgets from `com.mcal.ui` and `Composable`, `remember`, state/delegate operators
from `com.mcal.ui.runtime`. The `uiScope` above is a coroutine scope using the host UI dispatcher.
The preview owns its lifecycle/composition and waits for cancelled effect finalizers on close.
Its command canvas and approximate default text metrics are not native rendered pixel proof.

`InspectorPanel(snapshot, onSelect, maximumRows)` is also an ordinary composable and can be called
from extracted screens. Capture the source snapshot between scene operations, then render the panel
in a separate preview/window. Multiple panels retain independent row callbacks without app keys.
The receiver-based panel and `PreviewHarness.createWithScope` are SDK SPI behind `InternalUiApi`;
there is no ambiguous receiver/Fn0 `create` overload or legacy DSL source-compatibility claim.
`ComposableDevtoolsTest` exercises actual scene input, remembered state, joined effects and two
panels using a real captured tree; OS window/font behavior remains covered by the SDK host gates.

## Current-process memory

`ProcessMemory.sample()` is a built-in common API with no application adapter, scene or UI-thread
requirement. Every native query targets this process only. Sampling performs no telemetry, permission
prompt, filesystem enumeration or arbitrary file/PID access, and does not change process state.
It is independent of the frame profiler: sampling is explicit rather than an implicit OS query on
every rendered frame.

```kotlin
val memory = ProcessMemory.sample()
val status = memory.availability(ProcessMemoryMetric.ResidentBytes)
val currentResidentBytes: Long? = memory.residentBytes
```

Each metric has a capability and availability. `Available` always has a nonnegative byte value;
`Unsupported` means the backend does not expose that metric; `Unavailable` means it is supported
but this sample failed or could not be represented safely. Both latter states have a null value,
never a fabricated zero. The immutable capability object and source enum travel with the snapshot.
Individual fields are not an atomic accounting transaction and need not be monotonic between calls.

| Backend / source | Current metrics | Unexposed metrics and limits |
| --- | --- | --- |
| Linux x64/arm64 and Android Native x64/arm64 / `ProcSelfStatm` | `residentBytes` from resident pages; `virtualBytes` from address-space pages; both use this process's `sysconf(_SC_PAGESIZE)`. | Private committed bytes and JS heap fields stay unsupported. Linux statm RSS is kernel accounting and can be approximate; it is not peak RSS or private-only memory. |
| iOS device/simulator and macOS arm64/x64 / `AppleMachTaskBasicInfo` | `residentBytes = MACH_TASK_BASIC_INFO.resident_size`; `virtualBytes = virtual_size`. | No `resident_size_max`/peak RSS or `phys_footprint` substitution. Private committed bytes and JS fields stay unsupported. |
| Windows x64 / `WindowsProcessMemoryInfo` | `residentBytes = PROCESS_MEMORY_COUNTERS_EX.WorkingSetSize`; `privateCommittedBytes = PrivateUsage`, via `GetProcessMemoryInfo(GetCurrentProcess())`. | Virtual bytes are unsupported; working set is not private commitment or peak working set. The process pseudo handle is borrowed and never closed. |
| Wasm JS / `BrowserPerformanceMemory` | `javascriptHeapUsedBytes = performance.memory.usedJSHeapSize`; `javascriptHeapLimitBytes = jsHeapSizeLimit`, only where exposed. | OS resident/committed/virtual bytes are unsupported. Legacy browser heap metrics are approximate, engine-defined, potentially shared/incomplete and not app/window/process-exclusive. No polyfill or RSS inference is installed. |

Linux/Android open only the fixed `/proc/self/statm` using nonblocking/no-follow/close-on-exec flags,
read at most 513 bytes to reject content larger than the 512-byte limit, and close the descriptor in
`finally`. Parsing accepts exactly seven bounded ASCII decimal fields. Page multiplication, unsigned
native conversion and JS byte conversion check overflow/range; JS values must be finite nonnegative
safe integers. Proc read errors, invalid page sizes, failed Mach/PSAPI queries and invalid exposed JS
values produce typed unavailability. Browser queries are lazy and guard optional/throwing getters;
ordinary browsers/workers without this legacy feature legitimately expose no heap metrics.

Native calls use stack-scoped fixed-size buffers; there are no retained handles or shared mutable
sampler state. The Windows helper is a module-owned header-only PSAPI cinterop because the standard
Kotlin/Native Windows platform binding omits that API. It adds `psapi` linking, with no new NativeKit
Rust/runtime ABI, external system bridge or app-supplied platform implementation. Linux/Android
source sharing keeps each OS's sysconf constants in its own commonized source group.

These process metrics supplement logical RHI cache accounting. Neither source reports physical VRAM,
GPU execution/completion, allocator attribution, a hard RSS budget or system-wide free memory.

## Verification

Focused contracts are in `UiHostFramesTest`, `ObservedHostFrameProfilerTest` and
`HostFrameProfilerTest`: real scene counters/insets, deterministic phase/whole-host timers, idle and
skipped draws, provider recovery/failure, original exception identity, observer identity changes,
in-flight cancellation and idle scene cleanup. Existing preview/inspector tests remain independent.
`ProcessMemoryTest` covers field identity, malformed/truncated/oversized proc input, overflow,
capability/value consistency and finite JS bounds. `NativeProcessMemoryTest` queries the real current
process concurrently off the UI thread; `BrowserProcessMemoryTest` checks actual engine exposure
without inferring OS memory. Relevant common test runners are:

```sh
./gradlew :ui:linuxX64Test :devtools:linuxX64Test
./gradlew :ui:wasmJsBrowserTest :devtools:wasmJsBrowserTest
```

Use the SDK's normal selected-target/resource configuration and an installed Chrome for browser
execution. These common tests do not establish device graphics behavior or GPU completion timing.
