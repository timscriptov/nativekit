# Audio

This module is under development. The native PCM engine uses
[CPAL 0.18.2](https://github.com/RustAudio/cpal) (Apache-2.0) for device I/O and
[rtrb 0.4.1](https://github.com/mgeier/rtrb) (MIT OR Apache-2.0) for bounded frame queues.
The common Kotlin PCM API has supplied Native and browser drivers. The shared
Rust runtime retains the native driver and its 21 C ABI entries. These source
changes await a future SDK release; existing pinned runtime archives are unchanged.
The C ABI remains an internal driver boundary.

Application code uses `com.mcal.audio.AudioRuntime`, `AudioOutput` and `AudioInput`.
`AudioRuntime.open()` selects the SDK driver; applications do not implement a
platform adapter. Streams negotiate `PcmFormat` and expose state, device identity,
bounded queue size, statistics and a monotonic clock. For example, sending an
already prepared interleaved stereo array is common code:

```kotlin
val audio = AudioRuntime.open()
try {
    val output = audio.openOutput(AudioStreamOptions(sampleRate = 48000, channels = 2))
    check(audio.activate())
    output.writeFully(pcm)
    output.drain()
} finally {
    audio.closeAndJoin()
}
```

In a NativeKit window, use `window.audio.open()` or call `AudioRuntime.open()`
from `window.scope`; the latter inherits the same audio owner. The owner joins
all runtime teardown before the window's parent job completes. Stopping a window
closes microphone streams and cancels pending input requests. Returning to the
window does not restart recording: opening a new input is explicit and waits for
the previous input's disposal. Pausing a still-visible window, including for a
permission dialog, preserves the pending request. Output can continue while
stopped, subject to the OS background policy.

On the first audio open, the Android host initializes CPAL with one process-owned
JNI global reference to `ApplicationContext` and retains its matching native library. It does not retain
an Activity or its thread-local JNI environment. Activity recreation reuses this
process initialization. Microphone access uses the SDK's existing permission
broker; raw PCM does not require the recording encoder. Applications declare
microphone access through the application plugin and use the same common API.
Creating a window without using audio does not load or initialize the audio driver.
Initialization errors are returned by the audio open operation.

Offsets, counts and positions are whole frames. `write` accepts a prefix and waits
when its queue is full; `writeFully` sends the entire region. Cancellation can
leave an accepted prefix queued. `drain` waits for rendering into the OS callback,
not physical speaker playback. Non-finite samples are rejected before acceptance.
Closing a runtime cancels pending opens and joins all streams. Closed streams
retire from its registry, so a long-lived runtime does not retain their resources.

The browser uses WebAudio and an SDK-owned AudioWorklet with bounded PCM storage
and a recycled input-buffer pool. It needs a secure context and a CSP allowing its
Blob worklet module. No SharedArrayBuffer/cross-origin isolation is required.
Autoplay may leave a stream `Suspended`; call `activate()` from a user action.
Device selection is reported by capabilities and unsupported selections fail
explicitly. Browser timestamps estimate capture time in the runtime's clock
domain. A pending browser permission dialog cannot be programmatically dismissed;
if its result arrives after close, the SDK stops those late tracks immediately.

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
OS. Apple audio-session and microphone permission integration remain unfinished,
as do the higher-level mixer and effects APIs. Android device execution and
Apple/Windows host execution have not been verified.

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
