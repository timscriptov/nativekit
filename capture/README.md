# Capture

`ApplicationWindow.capture` is the SDK-owned camera and microphone provider.
Application code uses the same lifecycle and capture types in `commonMain`.
`CaptureFactory` is the SDK driver boundary; applications using a supplied window
host do not implement it.

Android currently supplies Camera2 preview, JPEG capture and AAC-LC microphone
recording in an M4A container. Device access and encoding run in the native
engine. The SDK's Android host supplies the OS permission dialogs. Video
recording and the default capture drivers for the other hosts remain unfinished;
check `capabilities` before exposing a use case.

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
used. Permission denial and permanent denial are reported separately through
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
session.startRecording(CaptureOutput(files, "recordings/voice.m4a"), CaptureKind.VOICE)
session.pauseRecording(true)
session.pauseRecording(false)
val clip = session.finishRecording()
// clip.path is relative to files. Read it with files.openRead(clip.path).
session.shutdown()
```

The storage ID is the same one used for the application's other files. Paths are
portable, relative file paths, with no OS directories in application code.
Parents must exist. A recording never overwrites an existing file. Cancellation,
device loss or encoding failure removes an unfinished file; a successfully
finalized recording remains available.

`Started` binds capture to window visibility, including a temporary system
permission dialog. The default, `Resumed`, is stricter: loss of interactive
foreground state suspends the binding and cancels pending operations. Choose the
lifecycle policy explicitly for the screen; neither policy keeps recording after
the window stops.

For a camera, bind `Preview` and `ImageCapture`, collect `session.frames`, and
display a frame's `resource` through the usual UI `Image` widget. The window
resolves these resources itself. `session.takePhoto()` returns a new JPEG byte
array from the latest owned preview frame; it does not modify a source file.
The current Android photo resolution is the selected preview resolution,
normally 640 × 480, with rotation and front-camera mirroring applied. Full sensor
resolution, zoom, flash and video are not yet supplied.

Only the latest frame is retained. `session.analyze` cancels obsolete analysis
when a newer frame arrives or the lifecycle stops. Hardware release is awaited
before replacement or camera switching. Backgrounding cancels an unfinished
recording; returning restores preview without restarting microphone recording.
`shutdown` and `unbindAll` wait for hardware cleanup, including during caller
cancellation. Keep the window's dispatcher and owning coroutine scope.

The native engine is built independently:

```sh
cargo test --locked --manifest-path capture/native/Cargo.toml
cargo build --locked --manifest-path capture/native/Cargo.toml --release \
  --target aarch64-linux-android
```

Android API 26 is the minimum. Release libraries use 16 KiB ELF load alignment.
Unit tests and compilation do not substitute for camera, microphone, codec and
permission checks on physical devices.
