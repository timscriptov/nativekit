# Media

The common Kotlin API opens stable `io.RandomAccessSource` inputs and decodes
normalized, interleaved Float32 audio. Applications do not implement a decoder
adapter. Kotlin/Native loads the SDK driver; Kotlin/Wasm uses the SDK module worker.
The current engine supports WAV, FLAC, MP3, AAC/ALAC in MP4, Vorbis in Ogg,
AIFF, CAF, WebM audio and MPEG audio. See [the engine contract](native/README.md)
for codec, timestamp and seek limitations. Opus, video, recording and hardware
decoding are not implemented by this module yet.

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
available to the host loader, or build `runtime/Cargo.toml` to embed these ABI
exports in the shared SDK library. The shared runtime is searched first. Its
source now includes Media; pinned published archives still predate these changes
and remain unchanged until the next SDK release.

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

## Audio player

`MediaRuntime.openAudioPlayer(source)` supplies the decoding and Audio drivers:

```kotlin
val media = openMediaRuntime()
try {
    val player = media.openAudioPlayer(source)
    player.play()
    // Observe player.state/outputState; position() queries the OS processing clock.
    player.pause()
    player.seek(10L * player.info.format.sampleRate)
    player.play()
    player.closeAndJoin()
} finally {
    media.closeAndJoin()
}
```

The player starts paused by default. `MediaAudioPlayerOptions.source` configures
its initial gain, effects, channel matrix and pause intent. `output` configures
its dedicated mixer/device output. A supplied `audio` runtime is borrowed;
otherwise the player owns an SDK runtime, inheriting the caller's `AudioOwner`
when present. The Media runtime must still be closed by its resource owner;
inheriting audio alone does not bind pending decoder opens to a window lifecycle.

Seek cancels and joins the old decoder and output before reprobe/seek of the
stable input. This clears queued source audio, converter history and effects.
The source stays open across seeks and replay. `play()` after `Ended` restarts
at the track's first available frame. Count/storage limits cover players and
pending opens; player PCM/timeline reservations share the Media budget. Audio
output/conversion/effect storage additionally uses Audio's own budgets. Timestamp
mapping uses a fixed-size segment ring and applies backpressure when full.

`Playing` describes intent; a browser output can remain `Suspended` until user
activation. Call `play()` or `activate()` directly from a browser user action.
Activation begins before queued controls and is still joined on close. Pause
returns without waiting for a blocked source read, retaining at most the current
decoded block plus bounded Audio/codec queues. Cancelling a control closes the
player because its partially replaced epoch cannot be safely resumed.

`position()` stays available during reads, a full output queue and seek. Its
generation changes on seek/replay; source frames/nanoseconds use the track's
timeline. `decodedFrames` counts PCM delivered to the player in this generation;
`pendingFrames` excludes codec lookahead. Converted/output counts describe the
source channel, excluding master tails. `complete` additionally waits for master
tails to reach the OS callback. Physical speaker time and deliberate effect delay
compensation remain outside this contract.

EOF releases the decoder and retains the output/observer, allowing queued OS
audio to finish naturally. Replay, seek or close releases that output. Decode
or output failure stops the epoch and is retained in `state`; close the player
to release its stable source and Audio runtime. Closing the Media runtime cancels
and joins all pending opens, controls, activations, reads and epoch disposal.

Actual player conformance uses `-PmediaPlayerNativeTests=true` together with
`mediaNativeTests`, or `-PmediaPlayerBrowserTests=true` together with
`mediaBrowserTests`. Linux audio tests also require SDK Audio driver lookup and
`NATIVEKIT_AUDIO_TEST_OUTPUT`/`NATIVEKIT_AUDIO_TEST_INPUT` loopback device IDs.
The separate `mediaPlayerAutoplayTests` browser test needs a fresh Chrome instance
requiring document user activation; run only `BrowserMediaPlayerAutoplayTest`.
