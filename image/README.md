# Image decoder (source integration in progress)

`native/` contains the shared Rust decoder for PNG, APNG, JPEG, GIF and WebP. ABI version 1
opens an owned encoded snapshot, reports dimensions and advances one complete straight-alpha
RGBA8 frame at a time into a caller-owned buffer. A handle is confined to one serialized caller;
its input and pixel buffers are never borrowed after a call. A short frame buffer does not consume
a frame. Close every handle, including after an error. Animation timing is returned in milliseconds
and the decoder reports end of sequence rather than accumulating frames.

The encoded input, dimensions, frame count, metadata and frame durations have explicit limits.
The decode budget reserves the input plus eight full RGBA workspaces before decoding. `ImagePool`
also reserves a caller-selected aggregate budget and maximum sequence count until each lease is
closed. Call `closeAndJoin` on the pool as part of window/application teardown. Frame snapshots
returned to callers are outside the pool budget. The image
crate's allocation limits are additionally applied where codecs support them, but codec-internal
allocations are not exact SDK cache accounting or a guarantee of total process RSS. On Wasm the
same Rust engine must be packaged as `nativekit/image/nativekit-image.wasm`; native hosts need the
symbols from `native/exports.txt` in the runtime. Browser packaging also needs the two worker-owned
scratch allocation symbols listed in `native/wasm-exports.txt` and the accompanying `.mjs` files.
Renderer upload and runtime packaging remain integration work. No compilation, host execution or
image-format tests have been run yet.


## Native window runtime binding

Native SDK hosts can opt into `ImageHostApi` and install
`NativeImageRuntime.context(libraryPath)` in an image pool/owner's parent coroutine
context. Selection is per owner and inherited by child decodes; it changes no
process environment or global registry. A selected path takes precedence over
`NATIVEKIT_RUNTIME_LIBRARY`, `NATIVEKIT_IMAGE_LIBRARY`, and platform defaults. An
explicit missing or incompatible library fails instead of trying an arbitrary
other runtime. Each sequence still acquires/closes its own native library handle.
Use an absolute file path for stable file selection or an intentional loader
basename; relative directory paths retain ordinary working-directory semantics.
The context's debug string does not expose the path.

Linux/Windows/macOS SDL and GTK window hosts pass the same computed runtime used
by text/capture into their image staging scope and window coroutine context.
macOS desktop bundles contain a Root dylib, so their default computed path is also
bound explicitly. iOS keeps environment/process-root lookup for its force-loaded
static Root archive. Unbound standalone native calls retain the existing lookup
policy. Explicit desktop runtimePath selects exactly that library. Browser loading
is unchanged. Common application AsyncImage calls require no native paths
or platform adapter.

Source tests cover precedence without evaluating fallback, concurrent/nested
scope isolation, supplemental host-context propagation, and desktop dylib versus unbound static-host lookup. The existing Linux host gate adds a real valid-default / missing
or incompatible explicit path / valid-default sequence. No builds or tests were
executed in this source-only lane.
