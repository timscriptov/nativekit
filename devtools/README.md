# Devtools

This opt-in module inspects a local `UiScene`; it sends no telemetry. `SceneInspector` captures a
bounded placement tree, queued invalidation observations and optional SDK graphics-cache accounting.
It does not capture node text, values, callbacks or password contents. Events are explicit known
causes, not a complete explanation of every internal invalidation. Drain and inspect only between
scene operations on the owning UI dispatcher. `InspectorPanel` renders a supplied snapshot in a
separate UI and `drawSelection` draws its selected clipped bounds on an SDK canvas.

`FrameProfiler` keeps a bounded ring of CPU wall-clock preparation/draw timings and scene counter
deltas. `beginFrame` measures the host's existing split operations without invoking scene work. The
session optionally captures `GraphicsDiagnostics` once, only when the whole host frame succeeds.
Wgpu reports retained CPU atlas bytes and logical RGBA image-cache bytes. These values are not
physical VRAM, GPU execution time or process memory; unsupported metrics remain unavailable.

A host can attach on its owning UI dispatcher without changing its insets or accessibility/present
ordering:

```kotlin
val frame = profiler.beginFrame(scene, device as? GraphicsDiagnostics)
try {
    frame.prepare { scene.prepare(width, height, insets) }
    // Publish accessibility and perform other existing host work here.
    if (render) {
        frame.draw { scene.draw(canvas, elapsedSeconds) }
        device.present()
    }
    val completed = frame.finish()
} finally {
    frame.close()
}
```

`prepare` runs once and `draw` at most once; `drawn=false` explicitly records a skipped draw. CPU
time outside the measured closures, including present, is excluded. Timings use monotonic elapsed
wall time and include scheduling/GC pauses inside a closure; they are not thread CPU utilization.
A completed observation means synchronous host work returned, not that asynchronous GPU execution
finished successfully. `hostSnapshot` returns correlated
cache/timing observations; existing `snapshot()` remains timing-only. The existing frame-driving
`frame(scene, canvas, width, height, elapsedSeconds)` API is preserved, with an additional overload
accepting `UiInsets` before elapsed time.

Only one unfinished session may retain a borrowed scene/cache capability. A throwing or cancelled
phase, invalid phase order, incomplete finish, or failed cache snapshot discards the frame and
releases its references. The `finally` close also discards a frame when other host work fails before
finish, including presentation. Closing the profiler cancels any current session and clears its
bounded history; it does not close the borrowed scene/device. Close on the UI dispatcher before
host resource teardown. No background jobs or asynchronous cleanup are introduced.

Automatic SDK host callsites remain **unwired**: this module supplies the session boundary but does
not install itself in platform loops. That integration and OS/browser execution remain separate
work; constructing a profiler alone does not collect host frames.

`PreviewHarness` owns a scene, lifecycle and saved-state registry and exposes deterministic frame
time, semantics, actions, pointer input and bounded waits. Its default text-width model is explicitly
approximate; pass a `TextEngineUiTextMeasurer` using SDK fonts when exact text geometry matters.
`RecordingCanvas` records bounded drawing commands, not pixels or shaped-glyph output. Pass a real
SDK `UiCanvas` to `frame` for the host renderer. Call `closeAndJoin` before shutting down the host UI
dispatcher so scene effects and native surface cleanup can finish.

Native and Wasm compilation, graphics execution, and device/browser behavior have not been verified
for this source handoff. Root integration must register `:devtools` with dependencies on `:ui`, `:rhi`,
`:lifecycle`, `:savedstate` and coroutines.
