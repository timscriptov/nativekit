# Native decoded receiver budget

After the Rustls provider fix, the public Kotlin Linux gate failed with an immediate peer
`Limit` event. The remote H264 reader reserved `64 * 65535 + 1920 * 1920 * 48 + encodedMaximum * 2`
bytes for every track before inspecting its SPS. A 64x48 peer therefore required 189530048 bytes (about 180.75MiB)
of receiver reservation under a 32MiB runtime owner budget. The prior Rust transport fixture had
256MiB and masked this error. Kotlin signaling and media limits were not the cause.

The native receiver now funds bounded storage in two stages against the same owner-wide maximum.
At track admission, the lease covers the 64-packet raw RTP ring, the H264 reorder window including
insertion/serialization transients, twice the configured access-unit maximum for vector growth,
and the fixed codec/parser envelope. Opus retains its existing 512KiB codec envelope. H264 starts
with no native decoder. The first complete validated SPS funds the existing conservative 48-byte
per coded pixel decoder/frame envelope before constructing the native decoder or decoding bytes.
Cropped display dimensions cannot understate coded allocation dimensions.

The pixel lease grows transactionally and retains its high-water value until the receiver drops.
A denied expansion changes neither lease accounting nor the prior decoder/frame. A successful
resolution change clears only the SDK-owned latest frame, destroys the old native decoder, then
constructs the new one; old and new native decoder allocations do not overlap. Returning a decoded
frame through the C ABI copies into caller-owned storage, which resetting the latest frame cannot
mutate. Native decoder and retained frame fields drop before the pixel lease. A fatal decoder
`Limit`/`Configuration` retires its remote queue immediately and returns both queue/pixel leases;
joined peer/runtime close still aborts and joins readers before clearing the remaining queues.

The SPS gate accepts bounded progressive 8-bit 4:2:0 baseline/main/extended/high configurations.
It checks SPS id, frame/picture-order widths, reference count (at most four), coded dimensions
(at most 1920 per side), crop validity, reserved flags, emulation prevention, stop/alignment bits,
and bounded optional VUI/HRD data. High-profile scaling lists have fixed list/entry counts and
bounded signed deltas; Golomb reads and picture-order cycles are capped. Unsupported depth,
chroma, interlacing, profiles or VUI reference buffering are rejected before handing network
configuration to the native codec. VUI buffering cannot exceed four frames or contradict the
reference count. Incomplete/malformed SPS is a configuration error.

SPS validation also scans the final assembled Annex-B access unit, including three/four-byte
prefixes, before native decode. A malformed slice/FU payload cannot inject an unbudgeted SPS via
an embedded start code. One access unit is limited to 1024 NALs and cannot contain conflicting
SPS dimensions. Only AVC NAL types 1..12 can reach native decode. Subset/SVC/MVC SPS,
SPS extension and coded slice extension NALs (including 13/15/20) are rejected in single,
STAP-A, reconstructed FU-A and final Annex-B paths, even after a decoder is warm. Existing
fragmented-SPS rejection and encoded-frame bounds remain enforced.

The public Rust transport fixture now uses the exact 33554432-byte Kotlin budget and public C ABI
for runtime/peer creation, offer/answer, locally exchanged ICE, state/events, PCM/RGBA writes,
decoded reads and joined close. It overwrites input buffers immediately after asynchronous writes,
requires decoded 48kHz PCM and 64x48 colored RGBA, rejects peer errors, and verifies all budget and
job ownership returned after close. The same setup reserves approximately 29.3MB at steady state,
including raw/reorder/assembly envelopes, instead of reserving unused maximum-resolution pixels.
No runtime option, public Kotlin gate deadline/assertion, stable API or C ABI changed.

Four source regression cases additionally exercise real encoded/decoded resolution changes,
retained frame ownership, denied growth with intact prior state, high-water accounting, repeated
open/close release, hostile/truncated SPS fields, VUI/ref-buffer limits and Annex-B injection/NAL
count limits, and extension injection into a real warm decoder without changing budget or
previous frames. Source formatting and diff checks do not prove these cases pass; this source lane
has not run Cargo, compiler, tests or a new runtime.

Root verification:

```sh
nativekit-task cargo test --manifest-path webrtc/native/Cargo.toml --locked --offline \
  --features combined-runtime-crypto --test crypto_provider -- --test-threads=1
nativekit-task cargo test --manifest-path webrtc/native/Cargo.toml --locked --offline \
  --features combined-runtime-crypto --lib -- --test-threads=1
```

The library suite retains the four previous test names (its transport case now crosses the public
C ABI at 32MiB) and adds four decoder budget/SPS cases. After these pass, root must rebuild and
snapshot/hash the fresh combined runtime and rerun the unchanged public Kotlin Native two-case
gate. Browser, native↔browser, STUN/TURN/device and other-host gates remain separate work.
