# Media decoding engine

This is the internal Rust decoding engine for the [common Media API](../README.md).
The common Kotlin bindings, owned player and browser resource build live in the
parent module. Video codecs, Opus and hardware decoding are not implemented yet.
Applications should use the common API rather than implement adapters around this
internal ABI.

The engine uses [Symphonia 0.6.1](https://docs.rs/symphonia/0.6.1/symphonia/)
(MPL-2.0) with its nonexperimental audio codecs and formats enabled. The engine's
own code is MIT. Its dependency sources and licenses are identified by Cargo.lock;
distribution must include the dependency notices and MPL source availability.
The core crate is included under vendor with its MPL license and two small fixes
for pointer-width overflow in buffered seeking and retained-history accounting.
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

Seeking discards pending PCM, recreates codec state and decodes a bounded preroll
before trimming the requested prefix. At EOF it reopens the demuxer over the same
owned stream; this avoids stale MP4/MKV traversal state. Transform padding is
trimmed to sample-precise packet duration and the declared track end. Encoder
delay remains subject to each container's support: MP4 edit lists are not applied
by the dependency. AAC perceptual-noise substitution can produce different valid
noise samples after a nonzero seek even when its sample timeline is exact.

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
