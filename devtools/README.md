# Devtools

This opt-in module inspects a local `UiScene`; it sends no telemetry. `SceneInspector` captures a
bounded placement tree, queued invalidation observations and optional SDK graphics-cache accounting.
It does not capture node text, values, callbacks or password contents. Events are explicit known
causes, not a complete explanation of every internal invalidation. Drain and inspect only between
scene operations on the owning UI dispatcher. `InspectorPanel` renders a supplied snapshot in a
separate UI and `drawSelection` draws its selected clipped bounds on an SDK canvas.

`FrameProfiler` keeps a bounded ring of CPU wall-clock preparation/draw timings and scene counter
deltas. `GraphicsDiagnostics` is an optional capability: Wgpu reports retained CPU atlas bytes and
logical RGBA image-cache bytes. These values are not physical VRAM, GPU execution time or process
memory; unsupported metrics remain unavailable.

`PreviewHarness` owns a scene, lifecycle and saved-state registry and exposes deterministic frame
time, semantics, actions, pointer input and bounded waits. Its default text-width model is explicitly
approximate; pass a `TextEngineUiTextMeasurer` using SDK fonts when exact text geometry matters.
`RecordingCanvas` records bounded drawing commands, not pixels or shaped-glyph output. Pass a real
SDK `UiCanvas` to `frame` for the host renderer. Call `closeAndJoin` before shutting down the host UI
dispatcher so scene effects and native surface cleanup can finish.

Native and Wasm compilation, graphics execution, and device/browser behavior have not been verified
for this source handoff. Root integration must register `:devtools` with dependencies on `:ui`, `:rhi`,
`:lifecycle`, `:savedstate` and coroutines.
