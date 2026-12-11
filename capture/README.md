# Capture

`ApplicationWindow.capture` is the SDK-owned camera and microphone provider.
Application code uses the same lifecycle and capture types in `commonMain`.
`CaptureFactory` is the SDK driver boundary; applications using a supplied window
host do not implement it.

Window coroutine scopes also carry a `CaptureOwner`. Device consumers such as
WebRTC inherit it to bind capture through the same provider and lifecycle.
Closing the owner cancels and joins pending permission/binding operations, then
awaits device release. Bindings cannot outlive their window; no platform adapter
is needed in application code.

Android supplies Camera2 preview, JPEG capture, AAC-LC microphone recording in
M4A, and H.264/AAC video in MP4. Device access and encoding run in the native
engine. The SDK's Android host supplies the OS permission dialogs. The browser
host also supplies preview, JPEG and voice/video recording with this common API.
Default capture drivers for the other hosts remain unfinished; check `capabilities`
before exposing a use case.

Declare the Android application's intended access in its existing Gradle plugin
configuration:

```kotlin
nativekit {
    camera.set(true)
    microphone.set(true)
}
```

Both settings default to `false`. The plugin declares optional hardware features
and packages the native driver and notices. No dialog appears until capture is
used. Android permission denial and permanent denial are reported separately through
`CaptureErrorCode.PermissionDenied` and `PermissionBlocked`.

For example, bind a microphone use case from the window's coroutine scope:

```kotlin
val files = FileSystem.applicationData("com.example.app")
files.createDirectories("recordings")
val session = window.capture.bindToLifecycle(
    window.scope,
    window.lifecycle,
    CaptureConfiguration(
        setOf(CaptureUseCase.AudioCapture),
        minimumActiveState = LifecycleState.Started,
    ),
)
// Invoke after state reports Ready, for example from the Record button.
val extension = window.capture.recordingExtension(CaptureKind.VOICE)
session.startRecording(CaptureOutput(files, "recordings/voice.$extension"), CaptureKind.VOICE)
session.pauseRecording(true)
session.pauseRecording(false)
val clip = session.finishRecording()
// clip.path is relative to files. Read it with files.openRead(clip.path).
session.shutdown()
```

The storage ID is the same one used for the application's other files. Paths are
portable, relative file paths, with no OS directories in application code.
Use `recordingExtension(kind)` to choose the host's container suffix from common
code; no platform check is needed. Parents must exist. A recording never overwrites an existing file. Cancellation,
device loss or encoding failure removes an unfinished file; a successfully
finalized recording remains available.

The default `Started` policy binds capture to window visibility, including a
temporary system permission dialog. `Resumed` is an explicit stricter option:
loss of interactive foreground state suspends the binding and cancels pending
operations. Neither policy keeps recording after the window stops.

For a camera, bind `Preview` and `ImageCapture`, collect `session.frames`, and
display a frame's `resource` through the usual UI `Image` widget. The window
resolves these resources itself. `session.takePhoto()` returns a new JPEG byte
array from the latest owned preview frame; it does not modify a source file.
The current Android photo resolution is the selected preview resolution,
normally 640 × 480, with rotation and front-camera mirroring applied. Full sensor
resolution, zoom and flash controls are not yet supplied.

For video, declare both camera and microphone access and bind `VideoCapture`
(with `Preview` if the screen also needs it). Pass `CaptureKind.VIDEO` or
`VIDEO_NOTE` to the same `startRecording` method, using a new path with the
provider's `recordingExtension(kind)` suffix (`mp4` on Android).
Both kinds produce a rectangular MP4; round presentation of a video note belongs
to the common UI. The recording uses a camera-supported YUV/encoder stream size,
normally 640 × 480, H.264 Baseline at a requested 30 fps and 2 Mbps, plus mono AAC.
Actual cadence follows the camera. The MP4 orientation is fixed at recording
start; the front preview is mirrored and the stored video is unmirrored.
Select the camera before recording; switching during a recording is unavailable.

Video pause keeps the preview live and closes the microphone. The encoder keeps
running, but paused samples are omitted. Each resumed video segment waits for a
keyframe, and both tracks remove the same paused intervals from their timestamps.
The tracks share a monotonic clock. Microphone hardware timestamps are preferred;
when unavailable, the input uses a timestamp estimated at its first read.
Hardware clock accuracy, codec behavior and A/V synchronization still require
physical device validation.

Encoder output waits in a bounded queue until both MP4 track formats are known.
Finishing disconnects the camera, drains both encoders and finalizes the container
before returning `RecordedClip`. A missing track, an encoder stall or a replaced
destination fails the operation; an unfinished output is removed.

Only the latest frame is retained. `session.analyze` cancels obsolete analysis
when a newer frame arrives or the lifecycle stops. Hardware release is awaited
before replacement or camera switching. Backgrounding cancels an unfinished
recording; returning restores preview without restarting microphone recording.
`shutdown` and `unbindAll` wait for hardware cleanup, including during caller
cancellation. Keep the window's dispatcher and owning coroutine scope.

## Browser recording

The browser window installs the driver automatically. Use the same configuration,
capture methods and application `FileSystem` as on Android. Camera and microphone
access require HTTPS or localhost and the browser's permission. A cancelled request
stops any stream that arrives after its owner has closed. Adding microphone access
keeps an existing preview alive; a rejected request leaves that preview usable.

The driver selects a supported WebM/Opus, Ogg/Opus or MP4 recording format. Obtain its suffix
from `window.capture.recordingExtension(kind)`; a recording's MIME type is returned
in `RecordedClip`. Both video kinds retain the camera stream's rectangular image.
The front preview is mirrored, while the recorded stream is unmirrored.

Encoded blobs are streamed into OPFS in blocks of at most 64 KiB. The SDK queue is
limited to 8 MiB and 32 blobs. Browser timeslices are hints; an oversized delivered
blob or a writer that cannot keep up fails the operation and removes its unfinished
file. Finishing waits for the final encoder data and storage commit.

Web Locks coordinate SDK writers and deletions between windows and tabs. A new
recording cannot overwrite an existing destination. Raw origin code that bypasses
the SDK's locks is outside this ownership protocol; OPFS handles identify a path,
not an inode after an external remove/recreate.

Pause stops MediaRecorder gathering and disables its audio track, while the camera
preview remains live. Backgrounding or closing the window stops all owned tracks
and awaits file cleanup. Returning never starts another recording automatically.
Hardware privacy-indicator behavior is controlled by the browser.

The native engine is built independently:

```sh
cargo test --locked --manifest-path capture/native/Cargo.toml
cargo rustc --locked --manifest-path capture/native/Cargo.toml --release \
  --target aarch64-linux-android --lib --crate-type cdylib
```

Android API 26 is the minimum. Release libraries use 16 KiB ELF load alignment.
Unit tests and compilation do not substitute for camera, microphone, codec and
permission checks on physical devices.
