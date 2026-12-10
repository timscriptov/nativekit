# Image decoder (source integration in progress)

`native/` contains the shared Rust decoder for PNG, APNG, JPEG, GIF and WebP. ABI version 1
opens an owned encoded snapshot, reports dimensions and advances one complete straight-alpha
RGBA8 frame at a time into a caller-owned buffer. A handle is confined to one serialized caller;
its input and pixel buffers are never borrowed after a call. A short frame buffer does not consume
a frame. Close every handle, including after an error. Animation timing is returned in milliseconds
and the decoder reports end of sequence rather than accumulating frames.

The encoded input, dimensions, frame count, metadata and frame durations have explicit limits.
The decode budget reserves the input plus eight full RGBA workspaces before decoding. The image
crate's allocation limits are additionally applied where codecs support them, but codec-internal
allocations are not exact SDK cache accounting or a guarantee of total process RSS. On Wasm the
same Rust engine must be packaged into the browser resource; native hosts need its symbols in the
runtime. Kotlin APIs, dispatch/cancellation, browser bindings and renderer adaptation are still
pending. No host execution or image-format tests have been run yet.
