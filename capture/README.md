# Camera and microphone capture

The common lifecycle/use-case layer is implemented. Built-in system device
drivers and default provider acquisition are still being moved into NativeKit;
this revision is not yet a complete camera/microphone package. The injectable
factory below is the backend boundary, not the intended setup burden for an
application using the finished SDK.

`CaptureProvider` owns a system `CaptureFactory`. Bind preview, photo, image
analysis, video or microphone recording to the same `Lifecycle` used by the UI:

```kotlin
val provider = CaptureProvider(systemCaptureFactory)
val session = provider.bindToLifecycle(
    captureScope,
    screenLifecycle,
    CaptureConfiguration(setOf(
        CaptureUseCase.Preview,
        CaptureUseCase.ImageCapture,
        CaptureUseCase.VideoCapture,
    )),
)
// session.frames and session.state are StateFlows.
val photo = session.takePhoto()
session.startRecording(outputPath, CaptureKind.VIDEO)
val file = session.finishRecording()
// Explicit replacement/disposal waits for device release.
provider.unbindAll()
```

The host supplies an owning coroutine scope on the dispatcher required by its
system backend. The default active state is `Resumed`. Suspension releases the
camera/microphone and cancels pending operations and permission requests.
Resuming restores preview; an interrupted recording is reported and never
restarts automatically. Destroying the lifecycle or cancelling the scope is
terminal. Rebinding waits for the previous binding to finish cleanup.
Use `session.retry()` to explicitly reopen a failed device while its owner is active.

Use `AudioCapture` with `CaptureKind.VOICE` for microphone-only recording. This
does not open a camera. Video currently includes audio. Capabilities report
whether photo, video, audio, pause and camera switching are available; unsupported
use cases fail before replacing an existing binding.

Backends may require exclusive camera access. The provider closes preview before
starting recording, uses the recording's frame stream while it runs, and restores
preview after finalization. Photo capture encodes an owned preview frame into new
JPEG bytes; it does not edit a file on the device. Sensor-resolution still capture,
zoom, focus and torch control are not part of this initial backend contract.

Bind `ImageAnalysis` and call `session.analyze { frame -> ... }` for QR or other
pixel processing. Only the latest frame is retained. A newer frame, suspension
or closure cancels obsolete analysis; analyzers must cooperate with cancellation.
Treat frame pixels as read-only and copy them before retaining or modifying them.

The module contains no UI toolkit, JVM bridge, permission dialog, file picker,
account storage, network transport or RTC signaling. SDK-owned system drivers must implement `CaptureFactory`, `CameraPreview` and
`CaptureRecording`, including device permissions and host lifetime. Supplying
these drivers and default provider acquisition is unfinished work in NativeKit.
Applications should use the eventual common default factory; the injectable
boundary remains useful for custom backends and tests. Secure browser contexts
and device availability are platform constraints. A successful Kotlin cross-build is not a camera device test.
