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
license notices are in `native/notices`. The full graph inventory contains 283 collected
notice sets and two explicit unresolved upstream-file gaps (precis-core 0.1.11 and
precis-profiles 0.1.13) listed in
`native/notices/locked/unresolved-notices.json`. The collector returns failure for these
gaps; distribution must resolve them first. This is not a patent-clearance/release claim.

`native/notices/NOTICE-AUDIT.json` records the six-gap review. Both r-efi versions include
an `AUTHORS` file with the full MIT grant/copyright inventory in the exact checksum-verified
registry archive; the collector now recognizes that notice. The two winapi GNU archives omit
VCS metadata and license files. Their entire non-generated payloads (1,390 i686 and 1,419 x64
files, including import libraries) match upstream revision
`9497609ef44cc9bcd16cd2411c0ee6ccaf5483aa`; the corresponding MIT/Apache notices were copied
from that pinned revision. `SOURCE.json` records source URLs, notice SHA-256 values and proof.
The two PRECIS archives contain dual-license declarations, while their recorded revisions are
unavailable upstream. Current main source does not match these archives; its license was not
substituted and no attribution was invented.

The existing collector retries unresolved/incomplete entries, preserves complete legacy caches,
checks newly recorded notice hashes, and accepts additional exact `.crate` cache directories
through repeatable `--archive-cache`. A bounded collection returned exit 1 for the two remaining
gaps. The network-disabled functional check verified unresolved retry, complete-cache reuse,
and retry after notice corruption. No compiler, Rust/Kotlin build, publication, or runtime test
was invoked for the notice review.

Verification status: source authored and dependency lock resolved only. No Kotlin compile,
native link, codec execution, browser loopback, STUN/TURN fixture or device/OS run has been
performed by this package worker. Root compilation/integration is required. Full package
completion requires real PCM/RGBA loopback plus loss/restart/cancellation/device tests on
supported hosts, and the root CaptureOwner hook/native device implementation integration.
