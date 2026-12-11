# NativeKit WebRTC

`com.mcal.webrtc` owns peer connections, explicit SDP/trickle-ICE signaling, ICE restart,
track/device state, bounded event queues, statistics and cancellable media bindings.
The caller exchanges signaling using its own SDK networking/server; the module has no
embedded STUN/TURN/signaling service or credentials. SDP, ICE and credentials have redacted
`toString` methods. They must not be sent to application logs.

Browser: native `RTCPeerConnection`, OS device permission/capture, raw SDK PCM sender,
canvas RGBA sender, bounded remote PCM extraction and latest RGBA receive frames.
`activate()` must run from a user action for the browser audio context. Encoded/RTP access
is intentionally reflected as unavailable in capabilities because the browser hides RTP.
The browser resource JAR contains `nativekit/webrtc/nativekit-webrtc.mjs`.

Native: exact locked webrtc-rs 0.17.3 handles SDP, ICE/STUN/TURN, DTLS/SRTP, RTP/RTCP and
Opus/VP8/H264 packetization. Source-built libopus and OpenH264 provide realtime PCM↔Opus
and RGBA↔H264 internally. Software H264 input requires even dimensions; camera helpers
adapt owned SDK RGBA pixels to the configured dimensions. Remote H264 SPS dimensions,
reference counts and access-unit/fragment sizes are validated before decoder allocation.
RTP reorder, media and signaling queues have explicit limits; no unbounded frame queue is used.
Native VP8 remains encoded transport only; raw native video tracks negotiate H264.

`WebRtcConfiguration.receiveMode` defaults to `Automatic`, preserving existing
negotiation and encoded RTP behavior. Select `Decoded` before creating a peer to
restrict receiving transceivers, including passive ones, to codecs the backend can
decode. Native selects Opus and H264 Baseline/Constrained Baseline with H264
packetization mode 1. Browser preferences use the codecs actually exposed by the
browser. If a required preference or compatible codec is unavailable, peer setup
or negotiation fails explicitly. Select `Rtp` on Native for encoded packets
without constructing decoded media; browsers reject that mode before opening a peer.
`capabilities.receiveModes` and `capabilities.decodedCodecs` describe the loaded
backend rather than assuming every compiled SDK can use a newer native runtime.
Automatic mode may negotiate a codec that Native exposes only as RTP; it does not
guarantee an RGBA frame for that codec. Browser codec support and profile details
remain dependent on the actual browser and device.

Use `sendMicrophone`, `playAudio`, `sendCamera` or `sendCapture` to compose directly with
SDK Audio/Capture devices and lifecycle ownership. Audio conversion uses SDK PcmConverter.
A borrowed AudioRuntime is preserved; a helper-created runtime is closed with its binding.
Bindings stop/await their pump before closing devices and removing tracks. Rebinding with a
new AudioRuntime device ID switches the microphone/output. SDK CaptureSession owns camera
switching, permissions and lifecycle. The automatic native device path opens SDK audio directly and inherits CaptureOwner from
its coroutine context (or the explicit WebRtcRuntime.open argument) for camera ownership.
Outside that context a camera open returns a Configuration error.

All runtimes, peers and media bindings implement `closeAndJoin`. Scope cancellation closes
transport/device ownership. Cancellation during a signaling mutation closes that peer;
cancellation while creating an unknown peer closes its runtime to avoid orphan handles.
Canceling a media write aborts and joins that operation. Event overflow fails/closes a peer,
so an ICE candidate is never silently discarded. Media overflow retains bounded recent data
and reports dropped audio/RTP positions. A per-runtime reservation budget bounds SDK queues,
codec working reservations and copied ingress jobs. Opaque platform/browser allocations are
outside that budget and platform execution must establish practical device limits.

The native executor is one process-shared two-worker Tokio runtime. Its parked threads and
fixed executor state remain until process exit, independent of how many runtimes are opened.
At most two additional blocking workers may be created; all native executor worker stacks
are configured to 1MiB.
Libraries containing its code are process-pinned. Runtime/peer close aborts and awaits owned
jobs/readers, stops transport callbacks, destroys tracks/codecs, clears native maps/queues,
and only then completes. No per-runtime executor thread is retained.

Integration hooks owned by the root integrator:

* Include `:webrtc` in settings; target setup follows the SDK root target matrix.
* Add `nativekit-webrtc = { path = "../webrtc/native" }` to the combined runtime crate and
  register all names in `native/exports.txt` in the Root symbol retention/lookup table.
* Package the source-built native code for Android arm64/x64, iOS arm64/simulator arm64,
  macOS arm64/x64, Linux x64/arm64 and Windows x64. No prebuilt codec blob is required.
* Build through the shared managed one-job slice. CMake/Ninja must inherit
  `CARGO_BUILD_JOBS=1`, `NUM_JOBS=1`, `CMAKE_BUILD_PARALLEL_LEVEL=1`.
  Cross builds require the normal NDK/Apple/MinGW C/C++ toolchains. OpenH264's source
  build explicitly recognizes these target families. Execution is still required on each host.
* Publish/package `webrtcResourcesJar` with browser application resources.
* Root supplies com.mcal.capture.CaptureOwner : CoroutineContext.Element with companion Key,
  val capabilities: CaptureCapabilities, suspend bind(CaptureConfiguration): CaptureSession,
  and closeAndJoin. SDK ApplicationWindow installs it beside AudioOwner/MediaOwner.
  The automatic device path already composes that hook; CaptureSession frames must supply
  owned RGBA for realtime encoding. Independent CameraPreview/CaptureSession helpers remain usable.
* Collect the full locked dependency inventory with `native/collect-notices.py` before
  distributing native artifacts; retain `native/notices` and Rust runtime notices.

OpenH264 is compiled from BSD-2-Clause source; Cisco's separate coverage for downloaded
Cisco binary modules does not apply to this self-built codec. Exact archive hashes and
license notices are in `native/notices`. The current lock inventory contains 290 collected
notice sets and zero unresolved sets. `native/notices/locked/unresolved-notices.json` is empty;
the collector still fails if any entry lacks verified notice provenance.

`native/notices/NOTICE-AUDIT.json` retains the original six-gap review and records the final
PRECIS proofs plus the five provider-feature lock additions. The r-efi `AUTHORS` grants and
full-payload winapi GNU proofs remain unchanged. The five added packages (aws-lc-rs, aws-lc-sys,
dunce, fs_extra and pkg-config) use notices bundled in their exact checksum-verified archives,
including nested aws-lc/fiat licenses. No binary or unrelated platform dependency was downloaded.

The recorded Cargo VCS revisions for precis-core 0.1.11 and precis-profiles 0.1.13 were
unavailable in the prior review; they were not retried or declared reachable here. Instead, all
17 core and 12 profiles authored nonmanifest files match official immutable historical commits
`8b3739983d6865319512cf8b8e864432933975ea` and
`ec2cce9c85efa44bb1486566132968d6f4fa14dc`. Their official MIT `LICENSE` bytes are bound to that
identical code and unchanged license/authors/repository metadata. The archive dual-license
declarations remain unchanged; no Apache notice text or attribution was invented.

These are **not exact whole-payload matches**. Authored `Cargo.toml.orig` bytes are retained and
compared: core changes two precis-tools workspace dependencies to the sibling's published
0.1.9 version; profiles changes its package version 0.1.12→0.1.13 and the precis-tools/core
workspace edges to sibling versions 0.1.9/0.1.11. The collector permits only those explicit
metadata differences, verifies workspace paths and sibling identities/versions, and checks
all packaged dependency options, features and license/identity metadata. Any additional authored
file or manifest difference fails closed. Generated Cargo.toml, Cargo.lock and VCS records are
separately inventoried by hash; `.orig` is never excluded or called generated. Both manifest byte
streams, exact diffs, full file hash inventories, official tree snapshots and workspace/sibling
proofs are in `native/notices/source-audits/precis-*/`; each locked `SOURCE.json` records the proof.

The existing collector retries unresolved/incomplete entries, preserves complete ordinary caches,
and checks recorded notice hashes. Alternate PRECIS publication proofs are revalidated on every
pass, including after notices are cached. With exact local archives and pinned official evidence,
regenerate without network access using:

```sh
nativekit-task python3 webrtc/native/collect-notices.py --offline --output webrtc/native/notices/locked
```

A bounded offline inventory returned exit 0 with all 290 sets collected. No Cargo/compiler,
Rust/Kotlin build, runtime test, publication or external message was invoked in this notice lane.
Root owns the central collector rerun and release review; this notice result does not complete
patent clearance or the remaining interoperability/device/host runtime gates.

Verification status: source authored and dependency lock resolved only. No Kotlin compile,
native link, codec execution, browser loopback, STUN/TURN fixture or device/OS run has been
performed by this package worker. Root compilation/integration is required. Full package
completion requires real PCM/RGBA loopback plus loss/restart/cancellation/device tests on
supported hosts, and the root CaptureOwner hook/native device implementation integration.

## Opt-in public Kotlin runtime gates

`WebRtcRuntimeConformanceTest` uses only public SDK APIs with two real peers and locally exchanged
SDP/ICE. It configures no STUN/TURN server, signaling service, microphone, or camera. The two cases
require actual ICE/DTLS connectivity, non-silent decoded 48 kHz PCM and decoded 64x48 RGBA color
patterns, then exercise new ICE credentials/candidates and a new media pattern after restart.
Caller PCM/RGBA buffers are overwritten after writes, and a retained decoded frame must remain
owned. Producer cancel/join, idempotent peer/runtime close, reuse of a two-peer runtime budget,
parent cancellation during live production, and fresh-runtime media reopening are covered.
Missing codec/media capabilities fail these gates; there is no stub backend, capability skip,
platform availability skip, or constructor-only success path.

The shared test source is in `src/runtimeConformanceTest`; the small Linux/browser environment
checks live in `src/nativeRuntimeTest` and `src/browserRuntimeTest`. Tests use real dispatcher
clocks for native networking/browser media, bounded operation/scenario deadlines, and joined
cleanup. Diagnostics contain stage, state names and counts; SDP, candidates, ICE credentials,
and raw backend exception messages/causes are omitted. Test-only browser flags allow synthetic
AudioContext activation and localhost host candidates; they do not request physical devices.

Linux x64 gate (root supplies the fresh combined runtime and independently computed SHA-256):

```sh
nativekit-task ./gradlew -PdevTarget=linuxX64 -PwebrtcNativeTests=true \
  -PwebrtcTestRuntime=/absolute/path/to/fresh/libnativekit_runtime.so \
  -PwebrtcTestRuntimeSha256=REPLACE_WITH_FRESH_SHA256 :webrtc:verifyWebRtcNativeRuntime
```

The gate verifies the file hash before execution, sets LD_PRELOAD to that exact library, and
requires the public webrtc-rs backend. This selects the fresh Root library ahead of basename
fallbacks. Root currently builds under
`/tmp/nativekit-windows-host-volume/net-native-target/debug/libnativekit_runtime.so`; snapshot
and hash it after the central build finishes before running Kotlin tests. Missing target,
runtime or hash fails before the native test process starts. LD_LIBRARY_PATH can supply actual
transitive dependencies. No old pinned runtime archive is used by this gate.

Chrome gate (CHROME_BIN must name an installed Chrome/Chromium executable):

```sh
nativekit-task ./gradlew -PdevTarget=wasmJs -PwebrtcBrowserTests=true :webrtc:verifyWebRtcBrowserRuntime
```

`stageWebRtcRuntimeGateResources` depends on the fresh `webrtcResourcesJar` and extracts its
actual packaged module. Gradle compares staged bytes with the JAR entry; test-only Karma config
checks the same SHA-256 and serves that module through a local route. It launches real headless
Chrome with test-only autoplay/timer flags and requires secure-context RTCPeerConnection,
AudioContext and canvas capture. The default browser task has no runtime gate dependency unless
`webrtcBrowserTests=true` is explicitly supplied.

The verification wrapper tasks require a fresh executed test task and both named cases in fresh
JUnit XML. Missing, stale, filtered, cached, skipped or empty suites fail; invoking a verification
wrapper without its gate flag fails. Ordinary KLIB builds do not run the runtime suites. These
Kotlin/Chrome gates have not been compiled or executed by this source worker; root owns the fresh
central run and resulting evidence. Native↔browser interoperability, loss/backpressure stress,
STUN/TURN fixtures, device capture, mobile/desktop host matrices and browser permission workflows
remain separate pending gates. Resolving notices does not complete runtime conformance.
