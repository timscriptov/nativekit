# Media decoding engine

This is the internal Rust decoding engine for the [common Media API](../README.md).
The common Kotlin bindings, owned player and browser resource build live in the
parent module. The encoded-video source feeds the supplied WebCodecs, GStreamer,
Android MediaCodec, Apple VideoToolbox and Windows Media Foundation drivers.
The common Kotlin A/V player is supplied by the parent module; additional
recording adapters and target-device validation remain pending.
Applications should use the common API rather than implement adapters around this
internal ABI.

The video container foundation preserves MP4 composition timestamps (`ctts` and
`trun`), fragment decode epochs (`tfdt`) and sync-sample metadata (`stss`, fragment
flags, Matroska SimpleBlock/BlockGroup flags). MP4 packets expose raw container
DTS and PTS = DTS + composition offset, without a decoder-specific DTS shift.
Video seeks select a sync sample by presentation time; fragmented sync scans
have a one-million-sample operation limit. Edit lists are still unsupported.
The owned VideoDemuxer/C ABI adds bounded short-read IO, codec configuration,
timestamps in signed nanoseconds, packet/byte budgets shared across each frame
read or seek, cooperative cancellation and latched failures. Audio and video
share the global pending/open handle count. Browser decoding lives in the SDK
worker; applications use the common Kotlin API.

`VideoFrameDecoder` supplies packed RGBA8 frames on Linux through dynamically
loaded GStreamer 1.18+ libraries and system codec plug-ins. Native frame ABI
functions are separate from encoded packet transport. The automatic path selects
compatible decoder factories without inserting parsers that rewrite timestamps;
software preference uses explicit codec elements. Caller sources are never read
by GStreamer threads. Owned packet copies, bounded queues, mapped frame strides,
EOS drain, keyframe preroll, cancellation and close use the same common lifecycle.
The host may use hardware internally; this backend does not claim that it did.
Run the `video_frames` system test with `NATIVEKIT_VIDEO_FIXTURES` for the actual
native decoder matrix. `tests/gstreamer_abi.c` checks the public C layouts used by
the optional bindings against the installed headers.

Generate the independent packet corpus with FFmpeg/FFprobe installed:

```sh
node media/native/tests/fixtures-video.mjs /tmp/nativekit-video-fixtures
NATIVEKIT_VIDEO_FIXTURES=/tmp/nativekit-video-fixtures \
  cargo test --manifest-path media/native/Cargo.toml --locked \
  --features system-tests --test packets -- --nocapture
```

The output directory must be empty. Tests cover H.264 B-frames in MP4/fMP4/MKV,
VP8/VP9 WebM, signed composition offsets, nonzero fragment epochs, mixed audio
and video, reordered track defaults, repeated seeks and malformed sample tables.
The generator keeps FFprobe's output but derives MP4 PTS/DTS independently from
ISO BMFF boxes. FFprobe 8.x has a known signed-CTS fragment timestamp error
([FFmpeg PR #25929](https://mail-archive.com/ffmpeg-devel@ffmpeg.org/msg191976.html));
the oracle checks that discrepancy explicitly instead of reproducing it.

The engine uses [Symphonia 0.6.1](https://docs.rs/symphonia/0.6.1/symphonia/)
(MPL-2.0) with its nonexperimental audio codecs and formats enabled. The engine's
own code is MIT. Its dependency sources and licenses are identified by Cargo.lock;
distribution must include the dependency notices and MPL source availability.
The Opus codec uses pinned pure-Rust symphonia-opus 0.1.3, without system libopus.
The Ogg, MP4 and Matroska crates carry local container corrections under vendor,
with their MPL licenses and descriptions in their READMEs.
The core crate is included under vendor with its MPL license, fixes for
pointer-width overflow in buffered seeking and retained-history accounting, and
optional container key-frame metadata on packets.
The exact upstream checksum and modifications are recorded in its README.

An owned decoder reads a stable random-access byte source in requests of at most
64 KiB. It retains a 64 KiB input window and one decoded Float32 packet, not the
entire encoded file or decoded track. Caller output contains whole interleaved
frames. A read returns one packet prefix with its position and an explicit EOF
flag. Rate, channel count and layout come from the decoded signal. Source data
is never modified. The source must retain its size and contents while open.

Source size, actual I/O bytes and packet work per operation, encoded packet size,
decoded packet frames, channels and rate have configurable limits. Defaults allow
up to eight channels, 384 kHz, 65536 frames per decoded packet and 64 concurrent
decoders including pending opens. Metadata artwork is skipped. These limits bound
SDK buffers and work; they are not an allocator sandbox for upstream demuxers and
codecs. A failing read or seek latches its error because codec state may have
changed. Invalid caller ranges do not consume PCM. Truncation, unsupported codecs,
format changes, cancellation and I/O errors are explicit failures.

Positions use the selected track's timeline in decoded sample-rate frames.
Some containers start after frame zero; `first_frame` reports the first available
PCM. `position_accuracy_frames` describes container timing precision. One means
sample-precise timing; a millisecond timebase at 48 kHz reports 48 frames of
uncertainty. Quantized packet timestamps do not make a continuous sample clock
jump within one tick; larger gaps are retained. The next frame after a seek is
reported with that precision. No speaker position or A/V synchronization is
claimed by this decoder API.

Opus supports mapping families 0 and 1 (1–8 channels). Header pre-skip and
Q7.8 gain are applied, MP4 dOps fields use their specified endianness, and WebM
CodecDelay/DiscardPadding retain sample precision. Family-1 Vorbis channel order
is converted to the canonical engine order. Unknown mapping families fail explicitly.
Xiph, fixed-size and EBML WebM lacing derive each Opus packet's duration from its
header, including 2.5 ms packets without DefaultDuration or BlockDuration; coarse
container ticks do not accumulate rounding errors between packets in a block.

Seeking discards pending PCM, recreates codec state and decodes a bounded preroll
before trimming the requested prefix. At EOF (and before every deterministic Opus replay) it reopens the demuxer over the same
owned stream; this avoids stale MP4/MKV traversal state. Transform padding is
trimmed to sample-precise packet duration and the declared track end. Encoder
delay remains subject to each container's support: MP4 edit lists are not applied
by the dependency. AAC perceptual-noise substitution can produce different valid
noise samples after a nonzero seek even when its sample timeline is exact. Opus
replays packets from the beginning to preserve deterministic predictor/noise state
and WebM clock rounding. It retains bounded packet/PCM storage, but seek work grows
with the target position and may exhaust the caller's IO/packet budget. Indexed
decoder checkpoints are not implemented yet.

The C header is an internal synchronous worker boundary. No operation belongs on
the hardware audio callback. Different decoders can operate concurrently; an
overlapping call on one decoder returns Busy. Stop is cooperative and independent
of its operation lock. A blocked source callback must honor host cancellation.
Await the call before destroying the decoder and releasing callback userdata.
Destroy refuses an active operation; after successful destruction no further
source callback occurs. Error JSON is thread-local and must be copied immediately.

The Wasm build exports the same decoder ABI plus a bounded call workspace and a
synchronous source import for an SDK-owned worker. It needs no shared memory.
The SDK browser worker and Kotlin source bridge use Asyncify for asynchronous IO;
the parent module builds and packages them with this decoder automatically.

Run the standalone engine tests with `cargo test --locked --manifest-path
media/native/Cargo.toml`. The `system-tests` feature also requires
`NATIVEKIT_MEDIA_FIXTURES` pointing to short, mono 48 kHz tone files named
`base.wav`, `flac.flac`, `mp3.mp3`, `aac.m4a`, `alac.m4a`, `vorbis.ogg`,
`aiff.aiff`, `caf.caf`, `webm.webm` and `mp2.mp2`. Generate these with the
corresponding FFmpeg encoders; no copyrighted media is required. Use 128 kb/s for
mono MP2 (the encoder's default 384 kb/s is invalid for that mode). The matrix
checks full decoding and five seeks against sequential PCM, allowing the stated
timestamp precision and AAC synthesized-noise tolerance. The Wasm test runs with
`node media/native/tests/wasm.mjs <engine.wasm> <fixture-directory>`.

Generate the independent Opus corpus with Node and FFmpeg/libopus (test tools only):

```sh
node media/native/tests/fixtures-opus.mjs /tmp/nativekit-opus-fixtures
NATIVEKIT_OPUS_FIXTURES=/tmp/nativekit-opus-fixtures cargo test --locked \
  --manifest-path media/native/Cargo.toml --features system-tests --test opus
```

Use an empty output directory. The generator requires FFmpeg, Python 3 and
a system libopus for the clipping reference. It creates synthetic audio and a hash
manifest; it does not download media or ship FFmpeg in the SDK.
The Opus system test uses `NATIVEKIT_OPUS_FIXTURES` with stereo
CELT in `celt.opus`, `celt.webm`, `celt.mp4`, unknown-size `live.webm`, mono SILK/Hybrid in `silk.opus` and
`hybrid.opus`, 5.1 family-1 audio in `surround.opus`, and a +6 dB header-gain
variants in `gain.opus` and `gain.mp4`, plus family-1 layouts in `channels-N.opus`
for N = 3, 4, 5, 7, 8. Each has an independent FFmpeg/libopus interleaved Float32
little-endian reference `<name>.f32`. Use a 2.371-second, 48 kHz synthetic source;
trim MP4's reference to its declared 113808 valid samples (FFmpeg emits the final
full Opus packet past the sample-table duration). Tests compare complete PCM,
continuous positions and four seeks, including the final sample after EOF.
The three `laced-{xiph,fixed,ebml}.webm` cases contain 2.5 ms Opus packets in
seven-packet blocks without declared frame/block durations. The matrix also includes a synthetic Chrome MediaRecorder fixture with
a clipped onset (`chrome-opus-transient.webm`). Opus normalization applies
stateful soft clipping to complete packets before container trimming; seek
replay resets that state. Its Xiph.Org attribution is in `OPUS-PCM-LICENSE`.
There are 18 files and 72 seeks in each Native/Wasm matrix.
`tests/worker-opus.mjs` runs the same matrix through actual asynchronous Wasm IO.
The Linux common-API integration test adds `-PmediaOpusTests=true` to
`-PmediaNativeTests=true` for `:media:linuxX64Test`, with the same fixture variable
and the freshly built Media library on `LD_LIBRARY_PATH`.
The platform browser tests also record real voice/video through SDK Capture,
write OPFS storage, decode with the common Media API and seek after EOF.
