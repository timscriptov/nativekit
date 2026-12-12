# Media

The common Kotlin API opens stable `io.RandomAccessSource` inputs and decodes
normalized, interleaved Float32 audio. Applications do not implement a decoder
adapter. Kotlin/Native loads the SDK driver; Kotlin/Wasm uses the SDK module worker.
The current engine supports WAV, FLAC, MP3, AAC/ALAC in MP4, Vorbis in Ogg,
AIFF, CAF, WebM audio and MPEG audio. Opus is decoded in Ogg, WebM/Matroska
and MP4 with encoder delay, end padding, header gain and canonical surround
channel order. See [the engine contract](native/README.md) for codec, timestamp
and seek limitations. The supplied video drivers use WebCodecs in Kotlin/Wasm,
GStreamer 1.18+ on Linux, MediaCodec/ImageReader on Android, VideoToolbox on
iOS/macOS, and Media Foundation/D3D11 on Windows. Codec availability depends on
the OS; unavailable codecs report typed `Unsupported`. The common A/V player
is supplied below. Recording adapters and target-device validation remain in progress.

## Video frames

```kotlin
val media = openMediaRuntime()
try {
    val video = media.openVideo(source)
    try {
        val rgba = ByteArray(video.info.frameBytes)
        while (true) {
            val frame = video.read(rgba)
            if (frame.end) break
            // Consume a complete RGBA8 sRGB frame at frame.timestampNanos.
        }
        video.seek(500_000_000L)
    } finally { video.closeAndJoin() }
} finally { media.closeAndJoin() }
```

Video uses the same source ownership, runtime/window lifetime, pending-open
cancellation and resource leases as audio. Output is tightly packed RGBA8; caller
arrays are never retained. Timestamps are meaningful when a read returns bytes.
Seeking decodes preroll from a random-access frame and retains the first frame
at/after the target within the advertised timestamp precision. A seek past the
last frame returns the requested timestamp and the next read reports EOF.

The browser driver supports H.264 with AVC configuration, VP8 and VP9 when
WebCodecs accepts the configuration. Hardware preferences are hints, and
`hardwareAccelerated` stays null when the browser does not reveal the result.
Frame dimensions and queue lengths are bounded. The runtime defaults to a
128 MiB SDK storage reservation budget (configurable up to 512 MiB); reservations
do not eagerly allocate memory and exclude opaque codec internals. MP4 edit lists
and HDR output are not supported yet. Matroska seeks currently replay from the
start under the operation IO and packet limits.
`maximumBufferedFrames` budgets SDK-owned converted pixel frames. WebCodecs
host-owned surfaces use a separate queue capped at 32 because a frame-threaded
codec can deliver a batch before JavaScript resumes an awaiting read. Encoded
backpressure follows `decodeQueueSize`; packets with no displayed output do not
accumulate a fictitious in-flight frame count. Opaque host surfaces remain
outside the SDK storage reservation, like native codec internals.
Browser frame reads convert readable YUV/RGB planes explicitly to sRGB, including
limited/full range, 8/10/12-bit samples, row padding and SDR color primaries. If a
hardware decoder supplies an opaque surface, the SDK retries a software decoder
and replays keyframe preroll to the current frame. The source stays owned by the
same decoder; a host with no readable output reports `Unsupported`. EOF flush
drains frames concurrently instead of collecting a complete delayed-frame burst.

Generate the video fixtures using `native/tests/fixtures-video.mjs`, then set
`NATIVEKIT_VIDEO_FIXTURES` and run `:media:wasmJsBrowserTest` with
`-PmediaVideoTests=true -PmediaBrowserTests=true` and the source-build tools below.
For Linux use `:media:linuxX64Test -PmediaNativeTests=true -PmediaNativeVideoTests=true`
with a fresh native driver in `LD_LIBRARY_PATH`. The same `openVideo` and frame
API is used; applications do not supply a Linux adapter. Install GStreamer's core,
app, video-conversion and codec plug-ins through the host's package manager.
The SDK dynamically loads these libraries only when opening a native video;
absence reports `Unsupported` and does not prevent Root or audio from loading.
`Automatic` uses the GStreamer factory rank; `PreferHardware` tries compatible
factories advertising the video-decoder hardware class first, then preserves the
usual fallback order. `PreferSoftware` uses software H.264, VP8 or VP9. Hardware
preferences are hints: a factory advertisement is not evidence that decoding
actually used hardware, so Linux reports unknown hardware use as null. Already parsed access units bypass extra parsers
which would rewrite legal container timestamps. Sources run on the SDK worker;
system codec threads receive owned packet copies. Frame maps honor row stride and
are released before returning packed RGBA8. Read/seek polling is cancellable and
has a 30-second deadline; source callbacks must honor cancellation and system
codec teardown is awaited. Defaults support portrait and landscape up to 1920 pixels
on either axis, subject to the runtime's shared storage budget.
H.264 VUI and VP9 color descriptions are retained before decoding; the drivers convert
the declared range, transfer curve and primaries to sRGB. Untagged SDR uses
BT.601 for SD or BT.709 for HD. PQ/HLG output is explicitly unsupported.

Android uses NDK APIs available since API24. Access units are converted from AVC
length prefixes to Annex B without changing their NAL payloads. Ordered YUV420
images honor crop rectangles and row/pixel strides; ImageReader never discards
an older frame. Codec timestamps have microsecond precision, advertised through
`positionAccuracyNanos`. No Java decoder adapter is needed.

Apple uses an owned VideoToolbox thread, asynchronous output callbacks and bounded
reference/B-picture groups. Retained CoreVideo NV12 buffers are mapped only while
converting their pixels. Frameworks are loaded internally. Windows creates COM,
Media Foundation and its transform on one MTA thread. Compatible transforms can
use a D3D11 device manager; DXGI images are read through a staging texture. CPU
NV12 buffers honor their actual pitch and display aperture. Windows timestamps
have 100-nanosecond precision. Media Foundation is loaded on demand, so its
absence does not stop Root or audio loading.

Run the target-OS integration matrix with `cargo test --manifest-path
media/native/Cargo.toml -p nativekit-media --features system-tests --test
video_platforms` and `NATIVEKIT_VIDEO_FIXTURES` pointing to the generated corpus.
These tests must execute on Android, Apple or Windows; cross-compilation alone
does not validate the host codec, driver or hardware path.

For an Apple device equipped for hardware H.264 decoding, run
`video_platforms videotoolbox_reports_actual_h264_hardware_decode -- --ignored --nocapture`
with the same Cargo options and fixture corpus. This separate check requires
VideoToolbox to confirm hardware decode after producing a frame. Do not count
the normal platform suite as a hardware pass. Windows may attach a D3D11
manager to a synchronous transform; that alone does not establish hardware use.
Android's default type-selected decoder reports unknown acceleration status.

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
from an inherited child coroutine. An owner also rejects entry into sibling
runtimes from its source callbacks, preventing mutual close/read dependency cycles.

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
implied. Opus seeks currently replay from the beginning for deterministic PCM;
long seeks can reach the configured per-operation IO or packet limit.

Runtime limits reserve SDK IO/PCM storage before accepting resources. Codec
internal allocations, caller buffers and worker module memory are outside that
reservation; it is not an allocator sandbox. Source requests are at most 64 KiB.
The browser worker caches at most 512 KiB of input ranges and retains one output
packet, not the whole input. Browser file positions are exact up to 2^53−1 bytes;
timestamps and seek frames travel as decimal strings and retain signed 64-bit
precision. Immutable `BrowserFiles` Blob inputs use bounded worker-local reads.
Other sources use asynchronous range callbacks through Asyncify. Worker commands
have a 30-second watchdog, which terminates the worker on an unresponsive driver.

Build the standalone native library explicitly as a dynamic library:

```sh
cargo rustc --locked --manifest-path media/native/Cargo.toml --release \
  --lib --crate-type cdylib
```

For cross builds, add `--target <host-triple>`. Make
`libnativekit_media.so`, `libnativekit_media.dylib` or `nativekit_media.dll`
available to the host loader, or build `runtime/Cargo.toml` to embed these ABI
exports in the shared SDK library. The shared runtime is searched first. Its
source now includes Media; pinned published archives still predate these changes
and remain unchanged until the next SDK release.

The NativeKit browser application plugin automatically includes Media's resource
JAR when Media is in the resolved SDK dependency graph, including transitive
dependencies. It installs the decoder, three worker/bridge modules, license
notices and source availability information at `nativekit/media/`. Applications
do not need Rust, Binaryen or application-owned worker/build adapters. Missing
driver resources fail the resource task before replacing its previous output.

When building the SDK itself from sources, use Rust 1.93.1 with the
`wasm32-unknown-unknown` target and Binaryen 134.a:

```sh
./gradlew :media:mediaResourcesJar -PdevTarget=wasmJs \
  -Pnativekit.wasmOpt=/path/to/binaryen-134.a/bin/wasm-opt --max-workers=1
```

`buildMediaBrowserResources` runs Cargo with locked dependencies, a 128 MiB
linear-memory maximum and one compiler job. It instruments asynchronous source
imports and indirect calls with Asyncify. The complete resource tree is installed
atomically under `build/browser-resources`; a failed compiler or transform keeps
the previous tree. `mediaResourcesJar` archives it reproducibly. Cargo's cache can
be moved with `-Pnativekit.mediaCargoTargetDir=/absolute/path`; ordinary Kotlin
compilation does not run either tool. Gradle `--offline` also applies to Cargo.

No shared-memory HTTP headers or JSPI are required. The bundle contains notices
for compiled Cargo packages, Cargo.lock, the modified MPL-2.0 core source and Rust
standard-library attribution. Browser compilation and tests use these source-built
resources; public distribution remains deferred until the next SDK release.

Conformance tests use `-PmediaNativeTests=true` (Linux driver on
`LD_LIBRARY_PATH`) or `-PmediaBrowserTests=true` (Chrome and the source-build tools
above). Browser tests build and serve the same resource bundle automatically.
`node media/native/tests/worker-engine.mjs <instrumented.wasm> <fixtures>`
also exercises all ten codec fixtures from the native engine tests with genuinely
asynchronous short input reads and seeks through the instrumented decoder.

## Window lifetime

`ApplicationWindow.media` is a lazy `MediaOwner`. The common API inherits it from
`window.scope`, without application platform adapters or manual teardown hooks:

```kotlin
window.scope.launch {
    val media = MediaRuntime.open()
    val player = media.openAudioPlayer(source)
    player.play()
}
```

The owner reserves a runtime slot before driver creation and owns pending opens,
reads, seeks and players. Window destruction or parent-scope cancellation cancels
operations immediately; `closeAndJoin()` waits for callback finalizers, source
cleanup and driver disposal. Hosts await these finalizers before
`application.closed()`. Media closes before the window Audio owner, so pending IO
can unwind while its output still exists. Cleanup failures are shared with
concurrent closers and do not skip disposal of other resources.

Backgrounding preserves decoders and players; OS audio policy still applies.
Manual runtime close releases its owner slot immediately, and repeated use does
not accumulate closed runtimes. `MediaOwnerOptions.maximumRuntimes` defaults to 8
(1–64). `openMediaRuntime(owner = window.media)` explicitly binds a runtime when
the calling scope does not inherit the window context. Without any owner, callers
must close the runtime themselves. Source callbacks cannot open/close their owner
or close its dependent Audio owner; these calls fail with `MediaFailure.Busy`
before modifying either owner.

Real window tests opt into `mediaHostTests` together with `linuxHostTests` or
`browserHostTests`; use drivers built from current sources. Browser Media host
tests automatically include the source-built Media resources. Older pinned native
archives do not include Media.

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
when present, or its Media owner's associated window Audio owner. An owned Media
runtime retains this association even when player creation runs in another scope.
Outside a Media owner, inheriting audio alone does not own pending decoder opens;
the caller must still close the Media runtime.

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

## A/V playback

`openVideoPlayer(source)` owns the stable input, video decoder, audio player and
playback epochs. Its common implementation uses the supplied native/browser
backends. `MediaVideoAudio.Required` reports missing audio/output as an error;
choose `Disabled` explicitly for silent video. Frames are immutable RGBA8 sRGB
snapshots in `player.frame`; `copyTo`/`copyPixels` provide caller-owned storage.
The flow retains the latest snapshot rather than accumulating a render queue.

The player previews a frame while paused. `play`, `pause`, `seek(timestampNanos)`
and replay preserve generation boundaries, so an old seek cannot publish over a
new one. Audio's consumed source timeline drives video; an underflow or suspended
audio output holds video. A monotonic pause-aware clock drives silent video and
the remainder after a shorter audio track. Physical display/speaker latency is
not compensated. Invoke `activate` directly from a browser user action when
needed. Await `closeAndJoin`, or let the enclosing Media/window owner close it.
Retaining old frame snapshots or making pixel copies uses the caller's budget.

The fragmented MP4 recorder's leading empty edit is preserved for untrimmed
tracks. Thus a track with delayed audio starts with silence on the video
timeline, including after an early seek. This is not general MP4 edit-list
support: edits requiring source-region trims, repetition or variable rates are
not applied. For the Linux skew regression, build both native drivers, route the
default ALSA output to an isolated virtual device, and point
`NATIVEKIT_CAPTURE_SKEW_MP4` at the synthetic `skew.mp4` generated by the
[Capture conformance gate](../capture/native/DESKTOP.md#required-fresh-gates).
Then run `:media:linuxX64Test` with `-PmediaNativeTests=true` and
`-PmediaCaptureSkewTests=true`, filtered to `*NativeMediaVideoPlayerTest*`.
