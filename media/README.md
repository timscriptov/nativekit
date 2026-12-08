# Media

The common Kotlin API opens stable `io.RandomAccessSource` inputs and decodes
normalized, interleaved Float32 audio. Applications do not implement a decoder
adapter. Kotlin/Native loads the SDK driver; Kotlin/Wasm uses the SDK module worker.
The current engine supports WAV, FLAC, MP3, AAC/ALAC in MP4, Vorbis in Ogg,
AIFF, CAF, WebM audio and MPEG audio. See [the engine contract](native/README.md)
for codec, timestamp and seek limitations. Opus, video, recording, hardware
decoding and a high-level audio player are not implemented by this module yet.

```kotlin
val media = openMediaRuntime()
try {
    val decoder = media.openAudio(source) // Transfers source ownership.
    val pcm = FloatArray(1024 * decoder.info.format.channels)
    while (true) {
        val result = decoder.read(pcm)
        // Consume result.frames, not the array capacity. Offset/count use frames.
        if (result.end) break
    }
    decoder.seek(48000)
    decoder.closeAndJoin()
} finally {
    media.closeAndJoin()
}
```

The input's size and contents must stay fixed until close. `closeSource=false`
borrows it instead. Accepted opens own their input even on failure, cancellation
or quota rejection. Reentrant calls from this runtime's source callbacks are
rejected before accepting another resource. Source callbacks may suspend and must
honor cancellation; they cannot invoke this same runtime or its decoders, including
from an inherited child coroutine.

The runtime owns pending opens, decoder operations and sources. `closeAndJoin`
cancels and joins them before unloading the driver or terminating its worker.
Concurrent closes share completion and errors. A cancelled read or seek closes
its decoder: an unknown consumed prefix must not be silently reused. A terminal
decode/IO failure is retained in `state`; invalid caller ranges do not consume or
poison the decoder. Other decoders remain independent. Per-decoder operations are
serialized, with at most 16 queued callers.

`firstFrame` and `timestampNanos` describe the source timeline, not a device clock.
`positionAccuracyFrames` reports container timestamp precision; it is not always
one. EOF is explicit and seeking can restart after EOF. No physical speaker clock,
MP4 edit-list gapless behavior, speaker layout remapping or AV synchronization is
implied.

Runtime limits reserve SDK IO/PCM storage before accepting resources. Codec
internal allocations, caller buffers and worker module memory are outside that
reservation; it is not an allocator sandbox. Source requests are at most 64 KiB.
The browser worker caches at most 512 KiB of input ranges and retains one output
packet, not the whole input. Browser file positions are exact up to 2^53−1 bytes;
timestamps and seek frames travel as decimal strings and retain signed 64-bit
precision. Immutable `BrowserFiles` Blob inputs use bounded worker-local reads.
Other sources use asynchronous range callbacks through Asyncify. Worker commands
have a 30-second watchdog, which terminates the worker on an unresponsive driver.

Build the native library with `media/native/Cargo.toml` and make
`libnativekit_media.so`, `libnativekit_media.dylib` or `nativekit_media.dll`
available to the host loader (or link these ABI exports into the shared SDK
runtime). The shared runtime is searched first. This module has not yet been
added to the shared runtime packaging.

For Wasm, package the three modules from
`src/wasmJsMain/resources/nativekit/media` together with `nativekit-media.wasm`
at `nativekit/media/` relative to the application's base URL. Build the raw Rust
Wasm with a 128 MiB memory maximum, then instrument asynchronous imports:

```sh
BINARYEN_CORES=1 wasm-opt nativekit_media.wasm -O2 --asyncify \
  --pass-arg=asyncify-imports@nativekit_media_host.read_at \
  --mvp-features --enable-reference-types --enable-multivalue \
  --enable-bulk-memory --enable-sign-ext --enable-mutable-globals \
  -o nativekit-media.wasm
```

Use Binaryen 134.a and Rust 1.93.1 with the locked dependencies. Indirect calls
must be instrumented too. No shared-memory HTTP headers or JSPI are required.
Keep the engine's dependency licenses with packaged drivers. Publishing and
host package integration are separate from compiling these Kotlin bindings.

Conformance tests use `-PmediaNativeTests=true` (Linux driver on
`LD_LIBRARY_PATH`) or `-PmediaBrowserTests=true` (Chrome plus
`NATIVEKIT_MEDIA_TEST_ASSETS` pointing to the three modules and instrumented
Wasm). `node media/native/tests/worker-engine.mjs <instrumented.wasm> <fixtures>`
also exercises all ten codec fixtures from the native engine tests with genuinely
asynchronous short input reads and seeks through the instrumented decoder.
