# Audio

This module is under development. The native PCM engine uses
[CPAL 0.18.2](https://github.com/RustAudio/cpal) (Apache-2.0) for device I/O and
[rtrb 0.4.1](https://github.com/mgeier/rtrb) (MIT OR Apache-2.0) for bounded frame queues. The common
Kotlin facade, browser driver and SDK host/permission integration are not ready
yet. This native C ABI is an internal driver boundary, not the finished app API.

The engine owns device control on a dedicated thread. Hardware callbacks only
convert PCM and move complete frames through preallocated SPSC queues. They do
not invoke managed code or application callbacks. An independent control worker
delivers wakeups. The runtime owns all streams and joins teardown before its
callback userdata can be released.

PCM is interleaved Float32. Device-native integer formats are converted internally.
Output underruns produce silence. Input overflow drops new frames, retains older
queued frames and reports the skipped positions at the next contiguous read.
Timestamps use each runtime's monotonic clock. Queue memory and stream counts are
bounded. A lost, rerouted or invalidated device terminates that stream; reopening
is explicit. The engine does not silently switch or restart a microphone.

Native driver compilation and tests do not establish device behavior on another
OS. Input permissions and platform audio-session policy must be supplied by the
SDK host before this module is presented as an application-facing library.

Linux uses CPAL's ALSA backend and requires the system `libasound` runtime. ALSA
may route through PipeWire or PulseAudio according to the machine's configuration.
Older PulseAudio ALSA plugins affected by [alsa-plugins #65](https://github.com/alsa-project/alsa-plugins/issues/65)
return a spurious I/O error during playback startup; those plugins need their upstream
latency fix. NativeKit reports the actual device error. The optional CPAL native
PulseAudio backend is not enabled.

`cargo test --locked --manifest-path audio/native/Cargo.toml` runs device-independent
PCM/ABI checks. The `system-tests` feature additionally requires a controlled ALSA
fixture: `NATIVEKIT_AUDIO_TEST_OUTPUT=alsa:nativekit_test_<id>_output` and
`NATIVEKIT_AUDIO_TEST_INPUT=alsa:nativekit_test_<id>_input`. The fixture must bind
these PCMs exclusively to an isolated virtual sink and its monitor, never a physical
microphone. Tests exercise actual stereo transfer, frame/timestamp ordering,
resource limits, pending-open cancellation and joined callback teardown.
