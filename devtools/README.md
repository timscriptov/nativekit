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

## Verification

Focused contracts are in `UiHostFramesTest`, `ObservedHostFrameProfilerTest` and
`HostFrameProfilerTest`: real scene counters/insets, deterministic phase/whole-host timers, idle and
skipped draws, provider recovery/failure, original exception identity, observer identity changes,
in-flight cancellation and idle scene cleanup. Existing preview/inspector tests remain independent.
Relevant common test runners are:

```sh
./gradlew :ui:linuxX64Test :devtools:linuxX64Test
./gradlew :ui:wasmJsBrowserTest :devtools:wasmJsBrowserTest
```

Use the SDK's normal selected-target/resource configuration and an installed Chrome for browser
execution. These common tests do not establish device graphics behavior or GPU completion timing.
