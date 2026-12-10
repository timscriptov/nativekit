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

`PcmEffect` provides the same stateful processors in common code on Native and
Wasm: gain with frame-counted ramps, stereo balance, eight biquad filter types,
feedback echo, a linked-channel peak limiter and peak/RMS metering. Chains retain
processor state between blocks, flatten nested chains, limit the total to 32
stages and reject repeated processor instances. Use distinct processors for
independent signals. Reset clears history and completes pending parameter ramps
at their target. Filter equations follow the
[W3C Audio EQ Cookbook](https://www.w3.org/TR/audio-eq-cookbook/).

For PCM already matching the output's negotiated format:

```kotlin
val meter = PcmLevelMeter(output.format)
val effects = PcmEffectChain(output.format, listOf(
    PcmGain(output.format, gainDb = -3.0),
    PcmBiquad(output.format, PcmBiquadSettings(PcmBiquadType.LowPass, 3000.0)),
    PcmPeakLimiter(output.format),
    meter,
))
effects.process(pcm)
output.writeFully(pcm)
val levels = meter.levels(resetAfterRead = true)
```

Processing modifies only the requested frame range of the caller's array. It
rejects non-finite input before changing history and preserves finite effect
headroom above 1; the limiter or output driver bounds the final signal. Echo
checks its retained sample budget before allocation. `bufferBytes` reports state
arrays, excluding object overhead and caller storage. Very small filter/echo
state below `1e-20` is zeroed to finish inaudible tails.

Serialize processing, configuration, metering and reset on one processing worker.
Processors retain no caller arrays and do not schedule device callbacks. The
limiter has instantaneous attack, exponential release and zero lookahead.

`AudioRuntime.openMixer()` opens one owned device output with independently
controlled PCM sources. The runtime and its SDK window owner close the mixer,
sources, pending opens and processing workers together. Applications use the
same API on Native and Wasm; no application platform adapter is required.

```kotlin
val mixer = runtime.openMixer()
runtime.activate() // From a user action when the browser requires audio activation.
val source = mixer.openChannel(sourceFormat)
source.setGainDb(-3.0, rampFrames = 240)
source.writeFully(sourcePcm)
source.finish()
source.drain()
source.closeAndJoin()
```

Sources can have different sample rates and channel counts; their converter and
channel matrix run on the mixer's worker. Each has a bounded source-frame queue,
gain ramps, stereo balance, pause, mute and peak/RMS metering. Pause retains queued
data and applies backpressure to writers. Mute advances the source while contributing
silence. Starvation inserts silence alongside active sources without skipping
future source samples. Idle mixers wait for work. Controls affect the next block;
already rendered or submitted samples cannot be retracted. Coefficient construction
runs outside mixer/runtime registry locks.

The master has gain ramps, a linked-channel peak limiter (enabled by default) and
metering. Accumulation uses Double precision before converting to Float32. No
application callback or managed DSP runs on the hardware audio callback. DSP time
advances with processed source/output frames.

Both `AudioMixerOptions.effects` and `AudioMixerChannelOptions.effects` accept
up to 32 ordered `PcmEffectSpec` descriptions: gain, stereo balance, biquad, echo
and limiter. Descriptions are immutable values; lists are snapshotted at opening.
Each source/master receives independent processor state. Validation and retained
storage accounting happen before large allocation. Processor construction runs
outside mixer/runtime registry locks, and no caller-owned mutable processor is
shared with the worker.

The signal order is conversion → source effect chain → source gain/balance/mute
→ sum → master effect chain → master gain/limiter → meter → device output.
Source effects therefore use the mixer's negotiated output format. Source faders
also control their audible effect tails. For example:

```kotlin
val track = mixer.openChannel(sourceFormat, AudioMixerChannelOptions(
    effects = listOf(
        PcmEffectSpec.Biquad(PcmBiquadSettings(PcmBiquadType.LowPass, 3000.0)),
        PcmEffectSpec.Echo(mixer.format.sampleRate / 10, feedback = .25),
    ),
    maximumTailMillis = 5000,
))
track.writeFully(sourcePcm)
mixer.finish()
mixer.drain()
```

Chains are fixed for the resource lifetime. Gain, balance, mute and pause remain
live controls. Replacing chains and more advanced bus routing remain separate
higher-level work; the standalone processors above also support custom source DSP.

`finish()` ends a source without discarding buffered samples. Its `Finished` state
means the converted source and its effect tail reached the output queue.
`source.drain()` snapshots the accepted input prefix; if input was already ended,
it also waits for the entire source effect tail. Extra effect/gap frames cannot
satisfy a later input fence. Resampling requires future source frames for lookahead,
or `finish()` to flush the last frames.

`mixer.finish()` ends accepted input in every source and rejects new sources and
writes. Await producers first; unaccepted caller data is not retained. Resume
paused sources to drain them. Calling `mixer.drain()` after `mixer.finish()` waits
for all sources, source tails, master tails and then the OS render callback.
Without `finish()`, it snapshots output already submitted. `mixer.phase` reports
the processing phase independently from the device's `mixer.state`.

`maximumTailMillis` limits extra silent frames inserted when input runs out, not
normal input PCM. Its default is ten seconds, configurable from zero to one minute.
Natural tails stop per frame, independently of block size. At the cap, the tail
fades over up to five milliseconds, processor history resets, and truncation is
reported by channel statistics or `mixer.tailTruncated`. Channel statistics separate
converted frames, inserted effect frames and total rendered/submitted frames.
While another source advances the mix, a starved source's effect tail may continue;
pausing freezes it and muting advances it silently. With no advancing source,
live chains retain history until more input or explicit source completion. Short
producer writes do not insert artificial tail/gap frames. Master tails flush when
all current sources have completed; `mixer.finish()` also prevents new input.

Neither drain operation promises physical speaker
completion. Closing a source also cancels its pending OS-drain wait while keeping
other sources alive. Rendered/submitted data and signals already accumulated in
shared master effects may still play after source close. Closing the mixer discards
remaining queues/tails and joins teardown.

Source queues, conversion tables/history, effect state, processing buffers and meters count
against both mixer and runtime storage budgets. Logical channels do not consume
extra physical stream slots. Pending resource opens are bounded separately.
Closing a source retires it, releases its storage lease and drops its large array
references, so keeping a closed source object does not keep its PCM buffers alive.
Output failure is observed even when every source is idle; reopening is explicit.

`mixer.openBus()` creates a bounded group with its own gain, mute, meter and
DSP chain. Pass `bus = group` to `openChannel`, or use `channel.setBus(group)`
for future processing blocks. A null bus routes directly to the master. The order
is source processing → bus sum/effects/gain/mute → master processing. Buses are
single-level and belong to one mixer. Closing a bus requires detaching or closing
its channels first; mixer close closes channels and buses together. Bus tails
are shared output and require `mixer.finish()` / `mixer.drain()` to await them.
Per-source playback positions exclude shared bus tails and delays.

`replaceEffects(specifications, maximumTailMillis)` on a mixer, channel or bus
atomically replaces future blocks and discards the previous processor history
and remaining tail. Already rendered output and accepted source PCM are retained.
The SDK copies descriptions and reserves the entire pending chain while the old
chain remains live. Validation, allocation or storage-limit failure preserves the
old chain. Initial chain storage remains conservatively reserved until its owner
closes; replacement storage is released on the next replacement or close. Source
and master replacement reject input that has already ended. DSP construction and
swapping are serialized with processing, outside hardware callbacks.

`source.playback()` reads a fresh device-processing position. Its input-frame and
nanosecond position advances only for converted PCM which reached the OS render
callback. Queued/submitted frames, device silence during underruns, effect-only
frames and the source's `Finished` state do not advance input position by themselves.
`convertedFrames` and `outputFrames` use the mixer's sample rate; output frames
also count that source's effect/gap contribution. Pending input and pending output
are reported separately. Pausing stops future processing, while already-queued
samples can still advance before the position stops.

```kotlin
val position = source.playback()
val progressSeconds = position.sourceNanos / 1_000_000_000.0
```

The position is measured at the OS callback. Device latency is reported separately;
speaker delay and deliberate source/master effect delays are not compensated.
`complete` covers an ended source and its own effect tail, excluding shared master
tails. Conversion to input position uses an exact integer ratio, clamps to accepted
input at EOF and saturates nanoseconds instead of overflowing.

Two bitmaps per in-flight device frame map mixed output to up to 64 sources. Their
fixed capacity is `output.queueFrames + blockFrames + 1`, costing 16 bytes per frame
against mixer/runtime storage budgets, independently of stream duration and source
count. Mapping covers partial device writes, reconciles consumption before write
publication, and clears old source bits before a slot is reused. A full history
applies backpressure until device progress is observed; mappings are not dropped.
Statistics/position queries remain available while writes or drains wait for browser
activation. Closing a mixer joins processing and releases the history arrays too.

`PcmConverter` converts interleaved Float32 between sample rates and channel
counts using the same common implementation on Native and Wasm. Equal rates use
a direct channel matrix with no lookahead. Other rates use a centered
Blackman-windowed sinc filter with interpolated phase rows and a cutoff below
the lower Nyquist frequency. The integer-ratio time cursor prevents accumulated
timing drift. This follows the bandlimited interpolation approach described in
[Digital Audio Resampling](https://ccrma.stanford.edu/~jos/resample/); the SDK
implementation and tests are independent.

For a PCM array in another format:

```kotlin
val converter = PcmConverter(sourceFormat, output.format)
val block = FloatArray(1024 * output.format.channels)
var sourceOffset = 0
while (!converter.finished) {
    val result = converter.process(
        sourcePcm, block,
        inputOffsetFrames = sourceOffset,
        endOfInput = true,
    )
    sourceOffset += result.consumedFrames
    output.writeFully(block, frames = result.producedFrames)
}
output.drain()
```

For streaming input, resubmit each unconsumed suffix before advancing to the next
block. Signal `endOfInput` on the last block or an empty input, then continue with
empty input until `finished`. EOF is accepted only with the whole supplied input;
it emits exactly `ceil(sourceFrames * outputRate / inputRate)` frames. The filter
uses zero padding outside the source and does not append a tail or shift the time
origin. `lookaheadFrames` reports the source buffering required before live output
can start. Input and output arrays must be distinct.

Source history, filter coefficients and scratch storage have a checked retained
byte budget. A full history returns partial or zero consumption until output has
space; it cannot grow with source length. Default channel matrices preserve equal
channel counts, duplicate mono into stereo, or average stereo into mono. Other
layouts require an explicit `PcmChannelMatrix`: a channel count alone cannot
identify speaker positions. Matrices copy their coefficients. Serialize conversion
and reset on one worker; reset discards history, phase, counters and EOF state.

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
OS. Apple audio-session and microphone permission drivers require native host execution.
Android device execution and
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

Device catalog observers are runtime-owned. `deviceCatalog` starts null, publishes
only changes to host/devices/truncation, and retains the final snapshot after close.
`deviceEvents` coalesces changes and reports refresh failures and terminal close;
slow collectors may skip intermediate events. Native runtimes refresh the real OS
catalog once per second through the existing driver. Browsers invalidate their
catalog on `mediaDevices.devicechange` and newly granted microphone access, with
SDK observation within the next polling interval. Closing the runtime cancels and
joins this observer and removes the browser listener. Monitoring does not open a
microphone or request permission. A failed/lost stream still requires explicit
close/reopen; catalog observation alone does not silently change a selected device.

`runtime.session` is supplied by the SDK runtimes. Session capabilities distinguish
category and route controls, microphone permission requests, and interruption
notifications. Default activation works with the SDK's stream ownership on all
platforms; deactivation closes and joins existing streams and pending opens, then
permits new streams. Closing the session prevents future stream opens. The browser
keeps autoplay suspension on its streams; explicit activation invokes the real
AudioContext resume operation from the caller's gesture. Logical session Active
means streams are permitted, independent of each stream's OS running state.

On iOS, the SDK configures and activates AVAudioSession. Automatic chooses Playback
until input is requested, then PlayAndRecord for the session's active period.
Explicit categories, mixing, default-speaker and Bluetooth input options map to
Apple category options. Process-wide activation is shared only by SDK runtimes
with compatible policies; conflicting live policies return DeviceBusy. Interruptions
and lost/reset media services close the runtime's streams and publish Interrupted;
recovery explicitly activates and reopens streams. Observers unregister on joined
close, and one runtime cannot deactivate another compatible active runtime.
macOS uses AVCaptureDevice microphone authorization; its unavailable iOS category
and route controls return Unsupported. Playback does not request microphone access.

Apple hosts must provide a nonblank Info.plist NSMicrophoneUsageDescription for
microphone use. Sandboxed macOS hosts also need the
com.apple.security.device.audio-input entitlement. Background audio is an explicit
host opt-in: iOS UIBackgroundModes includes audio only when background playback or
recording is intended. These packaging/lifecycle settings belong to SDK hosts.

Android sessions use the SDK NativeKitAndroid focus broker. The module owns
process-unique request tokens, waits for actual delayed focus grants, abandons on
cancel/deactivate/close, and interrupts on permanent/transient/duck focus loss.
The host installs suspend request/abandon callbacks using its UI dispatcher and
forwards real AudioManager changes through AndroidAudio.onFocusChanged. Host
recreation detaches the broker before releasing JNI references and abandons Java
requests; old callback tokens cannot activate a new session. Route options are
reported unsupported. Runtime microphone permission continues through the existing
SDK window permission host. Android focus host wiring and all target OS execution
remain separate integration requirements.

Device loss remains terminal for the affected native/browser stream. The SDK does
not silently rebind a selected/default device, replay accepted PCM, or transfer
its timestamps to a replacement. Recovery closes the old stream/mixer, explicitly
reactivates an interrupted session when needed, refreshes the catalog, and opens a
fresh stream/mixer using the desired device policy. Reopening negotiates a fresh
format and starts a fresh device/source playback-clock epoch. Callers must inspect
that format and establish a new synchronization origin; old consumed positions
and queued-frame accounting do not carry across devices. A default-device catalog
change by itself does not move an existing stream.
