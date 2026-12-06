# QR codes

`qr` encodes UTF-8 text or binary data and recognizes codes in luma8 or straight
RGBA8 pixels. The native and browser implementations use the same Rust engine.
They do not open a camera, request permission or interpret a scanned URL.

```kotlin
NativeQrCodec.open(libraryPath).use { codec ->
    val code = codec.encodeText("https://example.org", QrErrorCorrection.Medium)
    val raster = code.raster(scale = 5, quietZone = 4)
    val found = codec.decodeLuma(raster.width, raster.height, raster.pixels)
    val text = found.firstOrNull()?.textOrNull()
}
```

`QrCode` owns an immutable matrix. Draw with `code[x, y]`; `modules()` returns a
copy and belongs outside a pixel loop. Rasters are new caller-owned pixels.
Each detection owns its payload and four image-space corners. A later decode or
codec disposal cannot invalidate a previously returned detection. Binary payloads
remain bytes; `textOrNull()` rejects invalid UTF-8 without replacement characters.

Native calls and disposal are serialized. A codec may move between coroutine
workers and must be closed when its owning task/screen is disposed. The native
loader supports the combined `nk_runtime_lookup` ABI or a standalone QR library.
The host must package a runtime containing the QR ABI; an older renderer/text-only
runtime cannot supply these symbols. Apple static applications retain/export the
combined runtime entry point as described in the root README.

For Kotlin/Wasm, resolve `qr:<revision>:resources@jar` without transitive dependencies
and unpack its `nativekit/qr/` directory into the application's public assets
and load them before synchronous codec operations:

```kotlin
val codec = WasmQrCodec.open("nativekit/qr/nativekit-qr.mjs")
try {
    val code = codec.encodeText("hello")
} finally {
    codec.close()
}
```

The adapter loads `nativekit-qr.wasm` beside its module. An explicit `wasmUrl` can
override this location. Browser assets use HTTP(S); Node accepts file URLs.
Instances and decoder state belong to each opened codec, rather than a global
TeleMesh bridge. Cancelling opening releases a decoder that finishes loading late.
Returned arrays do not borrow Wasm linear memory.

To initialize once and create codecs synchronously later, load `WasmQrRuntime`.
It implements `QrCodecFactory` and shares compiled code, not decoder memory.
`NativeQrCodec.factory(libraryPath)` supplies the same factory interface on Native.
Create a codec for each camera/session and dispose it with that owner. Closing
the Wasm factory prevents creation and leaves existing codecs independently owned.

Use a worker for CPU processing. `CaptureSession.analyze` can provide a bounded
latest-frame stream; it does not make a synchronous decode interruptible midway.
The host supplies CPU pixels when its preview is a platform/GPU-only image.

Limits: 7089 text bytes, 2953 binary bytes, versions 1–40, up to 64 detections per
image, 16384 pixels per edge and 16777216 pixels per image. Row strides are in
bytes; padded rows are supported and trailing bytes are ignored. The typed API
accepts up to 128 MiB of input including padding. Encoding can reach QR capacity
before the byte limit, depending on payload and correction level.

The CPU crates are qrcodegen 1.8.0 (MIT) and quircs 0.10.3 (ISC). Third-party
notices accompany the native artifacts. No camera, file or network resource is
retained by synchronous codec operations.
