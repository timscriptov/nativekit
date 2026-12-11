# Native ↔ Chrome local interoperability gate

This fixture pairs one real source-built NativeKit WebRTC C-ABI peer with one real peer from
`nativekit-webrtc.mjs` in Chrome. It is separate from the already-tested native/native and
Chrome/Chrome Kotlin pairs. It does not patch SDP, codec negotiation, RTCPeerConnection, media
encoders or decoder output. A codec incompatibility is a failing interoperability result.

The fixture is source-only in this handoff. Its author has not launched it, Chrome, a native
runtime, builds or test processes. Root runs it after the active central matrix has terminated.
Only files under `webrtc/tests/native-browser` are added; production SDK sources, API, ABI,
locks and Gradle are untouched.

## Required fresh inputs

`harness.py` requires an absolute Root shared-library path and an independently calculated
SHA-256. It rejects non-Linux-x64 hosts, validates pointer/size widths and byte order, pins that
exact library for the process, checks WebRTC ABI 1, resolves all 15 header symbols through
`nk_runtime_lookup`, compares direct exports where present, and uses `dladdr` to verify every
address belongs to that exact Root snapshot. A second file hash after load rejects a changed
input. No basename/standalone/old archive fallback exists.

The browser module must match all of:

- The explicit `--module-sha256` value calculated independently by root.
- The current `--source-module` bytes from the SDK source checkout.
- The `nativekit/webrtc/nativekit-webrtc.mjs` entry in a fresh resources JAR whose full JAR hash
  is independently supplied through `--resources-sha256`.
- The same entry under the actual Gradle staging directory supplied with `--stage-directory`.

The HTTP server serves the verified JAR bytes directly from memory. Chrome also verifies those
served bytes with WebCrypto before importing the actual module. It never imports a copied test
implementation of the browser driver. Build/stage the JAR centrally; this script does not invoke
Gradle, Cargo, package managers or downloads.

The last root-provided native snapshot before this fixture handoff was ABI 1, SHA-256
`264d336aa34927689a0ea8a76962cd74cc3e3196913b58ed1223d26cc57d147b`.
This is evidence for that snapshot, not a default accepted hash. If root builds another runtime,
snapshot/hash that exact file and pass its actual new value; do not relabel an old binary.

## Root invocation

Run from the SDK checkout. Supply real absolute fresh paths and independently calculated hashes;
the report path must be new (the fixture never overwrites an existing report):

```sh
nativekit-task python3 webrtc/tests/native-browser/harness.py \
  --native-runtime /absolute/fresh/libnativekit_runtime.so \
  --native-sha256 FRESH_ROOT_SHA256 \
  --resources-jar /absolute/fresh/webrtc-resources.jar \
  --resources-sha256 FRESH_JAR_SHA256 \
  --stage-directory /absolute/current/webrtc/runtime-conformance-assets \
  --source-module /absolute/sdk/webrtc/src/wasmJsMain/resources/nativekit/webrtc/nativekit-webrtc.mjs \
  --module-sha256 FRESH_SOURCE_AND_PACKAGED_MODULE_SHA256 \
  --report /absolute/verification/native-browser-unique-run.json \
  --chrome /absolute/installed/chrome
```

`--chrome` is an explicit root-owned launch. It creates a private temporary profile and starts
real headless Chrome with the same autoplay/audio/local-candidate flags as the existing Kotlin
browser gate, plus background-network suppression. The fixture terminates, kills if necessary,
and joins that owned process before removing the profile. It does not attach to an existing
browser or close a user's browser.

For the separate passive-receive gate, use the same pinned arguments and a new
report path with `passive_harness.py` in place of `harness.py`. It runs three
independent sessions: Chrome to a Native decoded receiver without a local
video sender (two RGBA phases and retained-frame ownership), Chrome VP8 to a
Native RTP receiver without a local video sender (real nonempty packets and no
decoded frame), and Native H264 to a passive Browser decoded receiver. It also
requires Browser RTP mode to fail before peer creation. The VP8 scenario uses
Chrome's codec preference API to select the codec being tested; no SDP is edited.
The original duplex/restart fixture and its assertions remain unchanged.

If `--chrome` is omitted, the fixture prints a structured `ready` record with a local URL and
waits for root to launch an appropriately configured Chrome at that URL. Root then owns that
external browser process/profile. This mode does not silently skip browser execution: absence
of a real completed browser scenario fails at the overall deadline.

## Scenarios and independent oracles

Both runtimes use a 32 MiB owner budget, maximum one peer, and four tracks (two local, two
remote). Each peer adds actual SDK PCM and RGBA tracks before negotiation. Signaling exchanges
real offer/answer and trickled ICE in memory over the loopback HTTP fixture. The native peer is
the offerer; Chrome is the answerer. No STUN or TURN server is configured.

Round one requires:

1. Real ICE/DTLS `connected` states on both backends and successfully delivered local candidates.
2. Duplex decoded 48 kHz PCM and 64×48 RGBA. Native sends a 440 Hz tone; Chrome sends 660 Hz.
   Each sends a different two-color image. Input buffers are overwritten immediately after
   ingress, so borrowed asynchronous input cannot accidentally pass.
3. An actual native-initiated ICE restart with new offer and answer credentials on both sides,
   plus newly delivered candidates in both directions. Candidate delivery is paused/joined
   while remote descriptions change, then resumes; no SDP text is edited.
4. A second media phase: native 554 Hz and a new image; Chrome 880 Hz and a different new image.
   Old decoded media cannot satisfy the new phase. A retained browser-owned copy of an earlier
   decoded frame must remain unchanged.
5. Producer cancellation and join on both sides, stable accepted/write counters after a short
   observation interval, stopped/joined signaling, idempotent peer/runtime close, and real
   rejected operations on closed runtimes. Native close jobs follow cancel/release-and-join
   semantics before the pinned library can be released at process exit.

Round two opens fresh runtimes on both backends and must again connect and deliver both media
kinds in both directions before joined close. A constructor-only reopening does not pass.

PCM oracles run independently in Python and browser JS on the actual decoded API data. They
require finite bounded samples, correct layout/rate/channels, monotonic media timestamps and
nonnegative drop counts. A bounded rolling 0.5 s window uses its central 60%, RMS > 0.02,
interpolated positive Schmitt crossings, at least 50 cycles, 95% period consistency and low
median period deviation. Measured frequency must match the direction/phase's distinct source
tone within ±3 Hz. There is no expected-frequency bandpass or substitution of source buffers.
RGBA checks require the exact dimensions and owned byte count, then compare central patches of
both halves against the direction/phase's known RGB values (40-level channel tolerance, opaque
alpha). Pixels come from native decoded reads or the driver's received video/canvas path.

Browser decoded blocks/frames release their actual SDK leases in `finally`; native reads copy
out through the documented binary layouts. The report requires two rounds, all three complete
phases, actual native and browser media measurements, restart evidence and joined close. Missing,
empty, partial, cached or skipped scenarios cannot return success.

## Bounds, cleanup and diagnostics

The HTTP server binds only `127.0.0.1` with an ephemeral port. It is not port-forwarded. Host,
Origin and a per-run request token restrict POSTs; request/response/event/track queues are
bounded. There is no public signaling endpoint, external message, device capture, credential
configuration, binary download or publication. ICE uses actual same-host host candidates and
may use local interface addresses; the fixture is not a NAT traversal test.

Native operations have a 10 s deadline plus a bounded cancellation/release join; stages use
30 s deadlines, the whole scenario 180 s, and all owned worker/browser/server joins are bounded.
The parent handles runtime cleanup on failure even when the browser cannot finish its protocol.
The native library remains process-pinned until all work is stopped. Any cleanup failure changes
an otherwise successful result to failure.

Backend stdout/stderr are discarded at OS descriptor level, and the HTTP server does not log
requests. Chrome output is discarded. Only sanitized fixture status uses the saved output
stream. SDP, ICE candidates/credentials, request bodies, raw backend error messages and stack
traces are never persisted or printed. Reports contain input hashes, stage/error codes, state
names, codec MIME summaries, tone/image measurements and counters. A failing codec/media gate
must lead to production-driver investigation by root, not longer deadlines or altered codecs.

Root should first perform its desired source syntax review, then run this fixture against the
fresh runtime and current source-matching JAR/stage. A passing run proves this Linux-x64↔Chrome
synthetic-media/restart/lifecycle scenario only. STUN/TURN fixtures, loss/backpressure stress,
physical devices, mobile/desktop host matrices and other native/browser combinations remain
separate gates. No interoperability execution is claimed by this source-only commit.

For the opt-in local relay gate, invoke `relay_harness.py` with the same pinned
arguments and a new report path, including `--chrome`. It launches `/usr/bin/turnserver`
as an owned process using an owner-only temporary configuration with random credentials,
loopback-only listener/relay and permitted peer, and an ephemeral local port range. It
requires both peers to use relay-only ICE, and inspects Chrome's selected transport pair
for relay candidates on both ends after initial connection and after ICE restart. The
existing duplex media, retained-frame ownership, joined producer/signaling/runtime close,
and second-round reopening checks remain in force.

The first round now introduces actual selected-path loss before the existing SDK ICE restart:

1. After phase-zero duplex decoding and complete candidate gathering, require a succeeded
   selected pair whose local and remote candidates are both relay allocations in the owned
   server's initial range. SIGSTOP only that private child and confirm its Linux stopped state.
2. Drain decoded browser leases with `finally` release. After a two-second queue-drain grace,
   require at least three continuous seconds of unchanged Chrome inbound audio **and** video
   RTP byte/packet counters and independently unchanged Native decoded sample count and video
   timestamp. Both Native and Browser PCM/RGBA producer counters must still advance. Decoder
   concealment or an unchanged latest-image read alone cannot establish the browser traffic
   stall. Failure to establish the observation within twelve seconds fails the scenario.
3. Kill and join the stopped child, destroying its old allocations. Start a new owned coturn
   on the same loopback listener with a **disjoint** reserved relay-port range, and confirm a
   real transaction-matched STUN Binding success within five seconds. No firewall, public
   server, network namespace, Internet route or unrelated process is changed.
4. Execute the original SDK `restartIce`/offer/answer/trickle flow. Original candidate-count
   growth and credential checks remain; additionally require fresh ICE **ufrag and password**
   on both sides, compared only in memory. A succeeded post-restart selected pair must use
   relay candidates on both ends in the new disjoint range, so old allocation/candidate reuse
   cannot pass. This selected-pair wait is bounded by the existing thirty-second stage limit.
5. The original distinct phase-one decoded tones and images must then pass in both directions;
   a connection state, candidate count or stale decoded frame cannot establish media recovery.
   The original retained-frame and cancellation/join/reopen assertions still run afterward.

The per-run TURN authentication user/password stays unchanged because the SDK peer configuration
is unchanged; fresh credentials here mean the actual ICE ufrag/password pair, not rotated TURN
account credentials. The relay-specific browser orchestration is served from `relay_harness.py`
using exact checked anchors in `browser.mjs`. It does not modify that file or the verified SDK
module bytes; fixture source drift fails rather than silently dropping the loss phase. A strict
coordinator state machine requires the stopped-traffic, fresh-allocation, fresh-credential,
selected-relay-pair and resumed-decoded-media observations before success.

Relay runs use a bounded 240-second overall deadline for both rounds under the shared CPU budget.
Other fixtures retain their 180-second default; native jobs and individual thirty-second media/
connection stages keep their existing deadlines. Coturn termination/reaping has a five-second
join, escalates to KILL with a second five-second join, and makes any cleanup failure fail the
run. A stopped child is killed directly, including on coordinator/initialization failure, so it
cannot remain suspended after cancellation. Both owned configurations are removed after process
join. No TURN/ICE credential, candidate address/port, SDP, raw stats or process output is printed
or persisted. The report adds only fixed booleans, bounded quiet durations and selected-pair counts.
Port collisions, missing coturn/stats, a failed STUN readiness exchange, continued media traffic,
missing fresh relay candidates, failed recovery and timeouts all fail; none are skips.

This new loss/recovery phase is source-only and has **not** been executed by its author. The prior
explicit-restart relay result does not prove this outage phase; root must run the full fixture
against its actual fresh pinned runtime/JAR and inspect the new `relayLossRecovery` report.
