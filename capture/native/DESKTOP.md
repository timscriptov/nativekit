# Linux and Windows capture source handoff

This source milestone adds real GStreamer device/encoding graphs behind the existing capture ABI.
It has not been compiled, linked or executed. Source formatting and whitespace checks do not replace
fresh native, Kotlin, codec, filesystem or device gates.

## SDK integration

Root owns Gradle hierarchy, native packaging and host installation. Add `desktopMain` only for
Linux x64/arm64 and Windows x64, depending on nativeMain. `linuxMain` and mingwX64Main implement
the desktop loader/thread hooks. Android keeps its AndroidNativeMain loader extension and existing
capture ABI behavior; only the platform-neutral NativeCaptureEngine moved to nativeMain. Apple
adapters are outside this change and need no desktop expect/actual implementations.

The SDK window calls `DesktopCaptureFactory.create(windowScope, changed)` on its UI dispatcher.
Library/device/encoder probes run on Dispatchers.Default. Install the resulting factory in the
existing CaptureProvider/CaptureOwner boundary and call setActive from window visibility/lifecycle.
Call dispose immediately on teardown and await closeAndJoin (and owning window jobs) before releasing
native runtime resources. Application code uses the unchanged common capture APIs.

The Linux loader tries libnativekit_runtime.so before libnativekit_capture.so. Windows tries
nativekit_runtime.dll before nativekit_capture.dll. Direct exported symbols are preferred, followed
by nk_runtime_lookup. Desktop candidates must provide both additive probe symbols; an older combined
runtime cannot hide a freshly packaged standalone backend. Libraries remain process-owned while
session workers own their separately joined devices/encoders.

Register nk_capture_capabilities and nk_capture_probe_json in the root runtime lookup/export table,
in addition to all existing capture symbols. The capture ABI remains version 1; the additive probe
writes eight uint64 words: version, flags, camera count, microphone count, four reserved zeros.
Flags are photo=1, AAC/M4A=2, H264/AAC MP4=4, audio pause=8, video pause=16, flip=32.

## Real runtime dependencies and capabilities

The Rust crate dynamically loads real GStreamer 1.18+ core, app, video, GLib and GObject libraries.
Linux names are libgstreamer-1.0.so.0, libgstapp-1.0.so.0, libgstvideo-1.0.so.0,
libglib-2.0.so.0 and libgobject-2.0.so.0. Windows names use the corresponding lib*-0.dll names.
Windows loading uses the application's/default configured DLL directories; the SDK must package the
matching architecture/runtime and plugin dependencies. Root packaging controls plugin discovery,
versions, license notices and selected optional encoders. A loader error is not backend completion.

DeviceMonitor enumerates actual Video/Source and Audio/Source providers. Linux needs working camera
and microphone providers (for example V4L2 plus PulseAudio/PipeWire/ALSA); Windows needs the packaged
Media Foundation/DirectShow and WASAPI device-provider plugins. The selected default advertised
device is opened through GstDevice.create_element, not an application adapter or shell command.
Desktop facing/front/rear classification is unavailable, so flip is false and the default camera
is used for either facing request. Hot unplug, device contention, denied OS access and negotiation
failures are reported by the worker. Enumeration is not a permission grant and does not activate a
camera solely to calculate capabilities. Sandboxed Linux portal/PipeWire permission/device routing
and Windows application privacy/manifest configuration remain root host/package integration gates.

Photo capability also requires instantiated decodebin/videoconvert/videoscale/videorate/appsink
plugins. JPEG is encoded from owned RGBA by the existing Rust JPEG encoder. Audio additionally
requires an actual AAC+parser+fragmented-MP4 probe. Video additionally requires an actual H264+parser
probe through the same muxer. Each probe feeds known PCM/RGBA into appsrc, drains encoded packets
through EOS and checks real MP4 headers; finding a registry name alone is insufficient. Supported
candidates are avenc_aac, voaacenc, mfaacenc, fdkaacenc and x264enc, openh264enc, mfh264enc, with exact
chosen property strings and errors recorded in the JSON probe manifest. Unsupported combinations
are not advertised. Device enumeration refreshes per probe/open; encoder results are cached for
this process. Changed plugin installation requires a fresh process.

## Clock, pixels, queues and teardown

One input GstPipeline owns both real sources and their shared running clock. Camera data is decoded
and converted to system-memory RGBA at 640x480 with nominal 30fps; videorate never invents frames
before the first real timestamp or duplicates during a stall. Audio is S16LE, mono, 48000Hz. Sample
segments convert both tracks to the same running-time domain. Their start offsets are preserved.
Each pause edge is sampled by the owning worker against that clock; the shared Timeline trims PCM
at sample boundaries and excludes paused raw video before encoding. Removing raw frames before the
H264 encoder preserves complete reference chains across pauses. Encoders use mapped PTS/DTS and
AAC/H264 parsers feed one fragmented MP4 muxer. M4A is audio-only fragmented MP4, MIME audio/mp4.
Fresh consumer/player compatibility for this container choice remains required.

Camera appsink is conflated to two frames. Audio appsink blocks upstream at eight packets. Encoder
appsrc queues are checked against 8 MiB each; downstream queues and the output appsink also have
explicit limits. Rust sample copies and waveform history are bounded. Strided/negative-stride
RGBA maps are checked against their mapped allocation; output rotation is an exact pixel permutation.
Preview can rotate live. Recording orientation is fixed for that session; a changed native rotation
request fails explicitly instead of changing H264 dimensions halfway through the file. The Kotlin
desktop host uses zero display rotation.

Workers poll short input/output waits, reject missing/nonmonotonic timestamps, fail a five-second
input stall, and bound codec/container EOS draining to ten seconds. No application callback or
userdata is retained by GStreamer: the worker polls owned samples and the existing finish/JPEG
callbacks copy borrowed results synchronously. RAII transitions graphs to NULL and releases device,
buffer and codec references before the native session worker is joined. Misbehaving native device
plugins or blocked filesystem operations still require real OS teardown/timeout gates.

## Atomic output and cancellation linearization

Recording creates an exclusive staging file in a private sibling directory; the caller's final path
is absent while recording. Existing targets, including symlinks, are rejected and preserved.
After EOS, the staging file is synced before entering the desktop publication mutex. A hard-link
publication creates the final directory entry atomically and fails if anything already exists.
The output filesystem must support hard links (for example NTFS/ext4); unsupported filesystems fail
without replacing the target. Staging identity checks and private namespace cleanup preserve foreign
replacement files. Cleanup never removes the caller's final path and never recursively deletes a
staging directory. This is atomic visibility/no overwrite, not a power-loss directory-durability API.

Cancellation and final publication serialize through the same desktop-only mutex. A cancellation
that wins before commit prevents publication and removes owned staging state after teardown. If
publication wins, COMMITTED becomes terminal before releasing the mutex: later cancel/close cannot
rewrite native progress as cancelled or delete the completed final. Concurrent operations overlap
and one wins that serialization; cancellation may briefly wait for the publication operation.
Android never sets COMMITTED and retains its prior command behavior.

Kotlin still honors prompt coroutine cancellation. A caller cancelled after successful atomic commit
can observe CancellationException while the completed file already exists. The SDK cannot promise
rollback after commit. Source tests orchestrate cancellation before, overlapping with and after
publication, including foreign final/staging replacement preservation.

## Required fresh gates

Root should run the focused capture crate tests with its existing locked toolchain/one-job resource
wrapper, then the explicit ignored GStreamer fixtures. Ordinary tests cover exact pixels, pause
mapping, ownership/budgets, new-output semantics and publication races. GStreamer tests require a
fresh runtime and plugins; no missing-plugin skip counts as success. The fixture gate is:

```
CAPTURE_FIXTURE_DIR=<new empty directory> cargo test --locked --manifest-path capture/native/Cargo.toml desktop::tests -- --include-ignored --test-threads=1
python3 capture/native/tests/verify-fixtures.py <that directory>
```

The fixture suite uses real GStreamer videotestsrc/audiotestsrc, real AAC/H264 encoders and real MP4
output. The independent ffprobe/ffmpeg oracle checks codecs, dimensions, PCM frequency, color,
monotonic track timestamps, start skew, duration and pause removal. Compile/run
capture/native/tests/gstreamer_abi.c against the exact packaged GStreamer headers on Linux x64,
Linux arm64 and Windows x64 to check the public struct layouts/constants used by the loader.

Also compile nativeMain/AndroidNativeMain and the desktop Kotlin consumers; inspect fresh standalone
and combined-runtime exports/library identity. Then run common CaptureOwner lifecycle tests plus
fresh real-camera/RGBA/JPEG, microphone, M4A and H264/AAC MP4 host/device tests on Linux x64/arm64
and Windows x64. Include privacy denial, hot unplug, device contention, pause/resume/skew, cancellation
during input/drain/finish, bounded memory and fresh output replacement races. Verify all session
workers/device handles join before window/runtime release. None of these execution gates ran in
this source lane.

Encoder property/caps references used for the Windows graph:
[Media Foundation H264](https://gstreamer.freedesktop.org/documentation/mediafoundation/mfh264enc.html),
[Media Foundation AAC](https://gstreamer.freedesktop.org/documentation/mediafoundation/mfaacenc.html).
Video conversion negotiates each selected encoder's supported raw format (including NV12/I420);
it does not force the software encoder's format onto the Windows encoder.
