package com.mcal.capture

import com.mcal.lifecycle.Lifecycle
import com.mcal.io.FileSystem
import com.mcal.lifecycle.LifecycleState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class CaptureProviderTest {
    private lateinit var files: FileSystem
    private fun captureTest(block: suspend TestScope.() -> Unit): TestResult = runTest {
        files = FileSystem.applicationData("com.mcal.capture.tests")
        block()
    }
    private fun output(path: String) = CaptureOutput(files, path)
    private val cameraCases = setOf(CaptureUseCase.Preview, CaptureUseCase.ImageCapture, CaptureUseCase.VideoCapture, CaptureUseCase.ImageAnalysis)

    @Test fun defaultVisibilityBindingSurvivesPermissionDialogPauseButStopsInBackground() = captureTest {
        val factory = Devices()
        val lifecycle = Lifecycle(LifecycleState.Resumed)
        val session = CaptureProvider(factory).bindToLifecycle(this, lifecycle,
            CaptureConfiguration(setOf(CaptureUseCase.AudioCapture)))
        runCurrent()
        factory.permission = CompletableDeferred()
        val operation = async { session.startRecording(output("permission.m4a"), CaptureKind.VOICE) }
        runCurrent()
        lifecycle.moveTo(LifecycleState.Started); runCurrent()
        assertTrue(operation.isActive); assertTrue(factory.recordings.isEmpty())
        factory.permission!!.complete(Unit); operation.await(); runCurrent()
        assertEquals(CapturePhase.Recording, session.state.value.phase)
        assertEquals(1, factory.openDevices)
        lifecycle.moveTo(LifecycleState.Created); runCurrent()
        assertEquals(0, factory.openDevices)
        assertEquals(CaptureErrorCode.Interrupted, session.state.value.error?.code)
        lifecycle.moveTo(LifecycleState.Resumed); runCurrent()
        assertEquals(CapturePhase.Ready, session.state.value.phase)
        assertEquals(1, factory.recordings.size)
        session.shutdown()
    }

    @Test fun explicitInteractiveBindingCancelsPermissionsWhenResumedStateIsLost() = captureTest {
        val factory = Devices()
        val lifecycle = Lifecycle(LifecycleState.Resumed)
        val session = CaptureProvider(factory).bindToLifecycle(this, lifecycle,
            CaptureConfiguration(setOf(CaptureUseCase.AudioCapture), minimumActiveState = LifecycleState.Resumed))
        runCurrent(); factory.permission = CompletableDeferred()
        val operation = launch { session.startRecording(output("permission.m4a"), CaptureKind.VOICE) }
        runCurrent(); lifecycle.moveTo(LifecycleState.Started); runCurrent()
        assertTrue(operation.isCancelled); assertTrue(factory.recordings.isEmpty())
        factory.permission!!.complete(Unit); runCurrent()
        assertTrue(factory.recordings.isEmpty())
        session.shutdown()
    }

    @Test fun replacementAndCallerCancellationWaitForAsynchronousHardwareRelease() = captureTest {
        val factory = Devices(); factory.releaseGate = CompletableDeferred()
        val provider = CaptureProvider(factory); val lifecycle = Lifecycle(LifecycleState.Resumed)
        provider.bindToLifecycle(this, lifecycle, CaptureConfiguration(cameraCases)); runCurrent()
        val replacement = launch { provider.bindToLifecycle(this@captureTest, lifecycle, CaptureConfiguration(cameraCases)) }
        runCurrent(); assertEquals(1, factory.openDevices); assertEquals(1, factory.previews.size)
        replacement.cancel(); runCurrent(); assertEquals(1, factory.openDevices)
        factory.releaseGate!!.complete(Unit); replacement.join(); runCurrent()
        assertEquals(0, factory.openDevices); assertEquals(1, factory.previews.size)
        provider.bindToLifecycle(this, lifecycle, CaptureConfiguration(cameraCases)); runCurrent()
        assertEquals(1, factory.openDevices); provider.unbindAll(); assertEquals(0, factory.openDevices)
    }

    @Test fun visibilityReleasesDevicesAndNeverRestartsAnInterruptedRecording() = captureTest {
        val factory = Devices()
        val lifecycle = Lifecycle()
        val provider = CaptureProvider(factory)
        val session = provider.bindToLifecycle(this, lifecycle, CaptureConfiguration(cameraCases))
        runCurrent()
        assertTrue(factory.events.isEmpty())
        lifecycle.moveTo(LifecycleState.Resumed); runCurrent()
        session.startRecording(output("clip.webm"), CaptureKind.VIDEO)
        runCurrent()
        assertEquals(1, factory.openDevices)
        lifecycle.moveTo(LifecycleState.Created); runCurrent()
        assertEquals(0, factory.openDevices)
        assertEquals(CapturePhase.Suspended, session.state.value.phase)
        assertEquals(CaptureErrorCode.Interrupted, session.state.value.error?.code)
        assertNull(session.frames.value)
        lifecycle.moveTo(LifecycleState.Resumed); runCurrent()
        assertEquals(1, factory.recordings.size)
        assertEquals(2, factory.previews.size)
        assertEquals(CapturePhase.Ready, session.state.value.phase)
        lifecycle.moveTo(LifecycleState.Destroyed); advanceUntilIdle()
        assertEquals(0, factory.openDevices)
        assertEquals(CapturePhase.Closed, session.state.value.phase)
        session.shutdown(); provider.unbindAll()
        assertEquals(1, factory.recordings.single().closes)
    }

    @Test fun microphoneOnlyBindingDoesNotOpenCameraAndFinalizesItsFile() = captureTest {
        val factory = Devices()
        val owner = Lifecycle(LifecycleState.Resumed)
        val session = CaptureProvider(factory).bindToLifecycle(this, owner, CaptureConfiguration(setOf(CaptureUseCase.AudioCapture)))
        runCurrent()
        assertTrue(factory.events.isEmpty())
        session.startRecording(output("voice.ogg"), CaptureKind.VOICE)
        assertEquals(listOf("permission:false:true", "record:VOICE"), factory.events)
        session.pauseRecording(true)
        assertEquals(CapturePhase.Paused, session.state.value.phase)
        session.pauseRecording(false)
        factory.recordings.single().progress.value = ClipProgress(durationMs = 1300, peak = 123)
        runCurrent()
        assertEquals(123, session.state.value.progress.peak)
        val result = session.finishRecording()
        assertEquals("voice.ogg", result.path)
        assertEquals(1300L, result.durationMs)
        assertEquals(CapturePhase.Ready, session.state.value.phase)
        assertEquals(0, factory.openDevices)
        assertTrue(factory.previews.isEmpty())
        session.shutdown()
    }

    @Test fun recordingTakesOverPreviewAndPhotoUsesOwnedPixels() = captureTest {
        val factory = Devices()
        val session = CaptureProvider(factory).bindToLifecycle(this, Lifecycle(LifecycleState.Resumed), CaptureConfiguration(cameraCases))
        runCurrent()
        val camera = factory.previews.single()
        val pixels = byteArrayOf(11, 22, 33, -1)
        camera.frame.value = VideoFrame(1, 1, pixels, 1)
        runCurrent()
        val photo = session.takePhoto()
        assertContentEquals(pixels, photo)
        photo[0] = 0
        assertEquals(11.toByte(), pixels[0])
        session.startRecording(output("video.webm"), CaptureKind.VIDEO_NOTE)
        runCurrent()
        assertEquals(1, camera.closes)
        assertTrue(factory.events.indexOf("preview-close") < factory.events.indexOf("record:VIDEO_NOTE"))
        assertEquals(1, factory.maxOpenDevices)
        session.finishRecording(); runCurrent()
        assertEquals(1, factory.openDevices)
        assertEquals(2, factory.previews.size)
        session.shutdown()
        assertEquals(0, factory.openDevices)
    }

    @Test fun rebindingReleasesOldOwnerBeforeOpeningAnotherCamera() = captureTest {
        val factory = Devices()
        val provider = CaptureProvider(factory)
        val lifecycle = Lifecycle(LifecycleState.Resumed)
        val first = provider.bindToLifecycle(this, lifecycle, CaptureConfiguration(cameraCases))
        runCurrent()
        val second = provider.bindToLifecycle(this, lifecycle, CaptureConfiguration(cameraCases, rearCamera = false))
        runCurrent()
        assertEquals(CapturePhase.Closed, first.state.value.phase)
        assertEquals(1, factory.maxOpenDevices)
        assertFalse(second.state.value.rearCamera)
        provider.unbindAll()
        assertEquals(0, factory.openDevices)
    }

    @Test fun backgroundingCancelsPendingPermissionWithoutOpeningMicrophone() = captureTest {
        val factory = Devices()
        val lifecycle = Lifecycle(LifecycleState.Resumed)
        val session = CaptureProvider(factory).bindToLifecycle(this, lifecycle, CaptureConfiguration(setOf(CaptureUseCase.AudioCapture)))
        runCurrent()
        factory.permission = CompletableDeferred()
        val operation = async { session.startRecording(output("voice.ogg"), CaptureKind.VOICE) }
        runCurrent()
        lifecycle.moveTo(LifecycleState.Created); runCurrent()
        assertTrue(operation.isCancelled)
        assertTrue(factory.recordings.isEmpty())
        factory.permission!!.complete(Unit); runCurrent()
        assertTrue(factory.recordings.isEmpty())
        session.shutdown()
    }

    @Test fun callerCancellationDoesNotLeaveADeferredMicrophoneOpen() = captureTest {
        val factory = Devices()
        val session = CaptureProvider(factory).bindToLifecycle(this, Lifecycle(LifecycleState.Resumed), CaptureConfiguration(setOf(CaptureUseCase.AudioCapture)))
        runCurrent()
        factory.permission = CompletableDeferred()
        val operation = launch { session.startRecording(output("voice.ogg"), CaptureKind.VOICE) }
        runCurrent(); operation.cancelAndJoin()
        factory.permission!!.complete(Unit); runCurrent()
        assertTrue(factory.recordings.isEmpty())
        assertEquals(CapturePhase.Ready, session.state.value.phase)
        session.shutdown()
    }

    @Test fun permissionDenialPreservesWorkingPreviewAndAllowsRetry() = captureTest {
        val factory = Devices()
        val session = CaptureProvider(factory).bindToLifecycle(this, Lifecycle(LifecycleState.Resumed), CaptureConfiguration(cameraCases))
        runCurrent()
        factory.permissionFailure = true
        assertFailsWith<IllegalArgumentException> { session.startRecording(output("video.webm"), CaptureKind.VIDEO) }
        assertEquals(1, factory.openDevices)
        assertEquals(0, factory.previews.single().closes)
        assertEquals(CapturePhase.Ready, session.state.value.phase)
        factory.permissionFailure = false
        session.startRecording(output("video.webm"), CaptureKind.VIDEO)
        session.shutdown()
    }

    @Test fun deviceLossClearsFramesAndClosesTheDeviceExactlyOnce() = captureTest {
        val factory = Devices()
        val session = CaptureProvider(factory).bindToLifecycle(this, Lifecycle(LifecycleState.Resumed), CaptureConfiguration(cameraCases))
        runCurrent()
        val preview = factory.previews.single()
        preview.frame.value = VideoFrame(1, 1, ByteArray(4), 1); runCurrent()
        preview.error.value = "camera disconnected"; runCurrent()
        assertEquals(CapturePhase.Failed, session.state.value.phase)
        assertEquals("camera disconnected", session.state.value.error?.message)
        assertNull(session.frames.value)
        assertEquals(0, factory.openDevices)
        preview.frame.value = VideoFrame(1, 1, ByteArray(4), 2); runCurrent()
        assertNull(session.frames.value)
        session.shutdown()
        assertEquals(1, preview.closes)
    }

    @Test fun unsupportedUseCasesDoNotTearDownAnExistingBinding() = captureTest {
        val factory = Devices(CaptureCapabilities(photo = true))
        val provider = CaptureProvider(factory)
        val lifecycle = Lifecycle(LifecycleState.Resumed)
        val session = provider.bindToLifecycle(this, lifecycle, CaptureConfiguration(setOf(CaptureUseCase.Preview)))
        runCurrent()
        assertFailsWith<CaptureException> { provider.bindToLifecycle(this, lifecycle, CaptureConfiguration(setOf(CaptureUseCase.VideoCapture))) }
        assertEquals(1, factory.openDevices)
        assertEquals(CapturePhase.Ready, session.state.value.phase)
        assertFailsWith<CaptureException> { session.startRecording(output("file.ogg"), CaptureKind.VOICE) }
        session.shutdown()
    }

    @Test fun parentCancellationReleasesCaptureWithoutAnExplicitUnbind() = captureTest {
        val factory = Devices()
        val parent = Job(coroutineContext[Job])
        val session = CaptureProvider(factory).bindToLifecycle(CoroutineScope(coroutineContext + parent), Lifecycle(LifecycleState.Resumed), CaptureConfiguration(cameraCases))
        runCurrent()
        assertEquals(1, factory.openDevices)
        parent.cancelAndJoin()
        assertEquals(0, factory.openDevices)
        assertEquals(CapturePhase.Closed, session.state.value.phase)
    }

    @Test fun analysisKeepsOnlyLatestFrameAndCancelsWhenOwnerStops() = captureTest {
        val factory = Devices()
        val lifecycle = Lifecycle(LifecycleState.Resumed)
        val session = CaptureProvider(factory).bindToLifecycle(this, lifecycle, CaptureConfiguration(cameraCases))
        runCurrent()
        val events = mutableListOf<String>()
        val analysis = launch {
            session.analyze { frame ->
                events += "start:${frame.serial}"
                try { awaitCancellation() } finally { events += "stop:${frame.serial}" }
            }
        }
        runCurrent()
        val camera = factory.previews.single()
        camera.frame.value = VideoFrame(1, 1, ByteArray(4), 1); runCurrent()
        camera.frame.value = VideoFrame(1, 1, ByteArray(4), 2)
        camera.frame.value = VideoFrame(1, 1, ByteArray(4), 3); runCurrent()
        lifecycle.moveTo(LifecycleState.Created); runCurrent()
        assertEquals(listOf("start:1", "stop:1", "start:3", "stop:3"), events)
        session.shutdown(); analysis.join()
    }

    @Test fun successfulFileSurvivesFailureToReopenThePreview() = captureTest {
        val factory = Devices()
        val session = CaptureProvider(factory).bindToLifecycle(this, Lifecycle(LifecycleState.Resumed), CaptureConfiguration(cameraCases))
        runCurrent()
        session.startRecording(output("video.webm"), CaptureKind.VIDEO)
        factory.failCamera = true
        assertEquals("video.webm", session.finishRecording().path)
        assertEquals(CapturePhase.Failed, session.state.value.phase)
        assertEquals(0, factory.openDevices)
        session.shutdown()
    }

    @Test fun cancellationBeforeFirstDispatchStillClosesTheBinding() = captureTest {
        val factory = Devices()
        val parent = Job(coroutineContext[Job])
        val session = CaptureProvider(factory).bindToLifecycle(CoroutineScope(coroutineContext + parent), Lifecycle(LifecycleState.Resumed), CaptureConfiguration(cameraCases))
        parent.cancelAndJoin()
        assertEquals(CapturePhase.Closed, session.state.value.phase)
        assertTrue(factory.events.isEmpty())
        assertEquals(0, factory.openDevices)
    }

    @Test fun retryAfterDeviceLossUsesNewCameraAndIgnoresOldCallbacks() = captureTest {
        val factory = Devices()
        val session = CaptureProvider(factory).bindToLifecycle(this, Lifecycle(LifecycleState.Resumed), CaptureConfiguration(cameraCases))
        runCurrent()
        val old = factory.previews.single()
        old.error.value = "device lost"; runCurrent()
        session.retry(); runCurrent()
        val next = factory.previews.last()
        assertNotSame(old, next)
        assertEquals(1, factory.openDevices)
        assertEquals(CapturePhase.Ready, session.state.value.phase)
        assertNull(session.state.value.error)
        old.frame.value = VideoFrame(1, 1, ByteArray(4), 1); runCurrent()
        assertNull(session.frames.value)
        next.frame.value = VideoFrame(1, 1, ByteArray(4), 2); runCurrent()
        assertEquals(2L, session.frames.value?.serial)
        session.shutdown()
    }

    @Test fun selectedCameraIsPreparedBeforeOpeningOrRecording() = captureTest {
        val factory = Devices()
        val session = CaptureProvider(factory).bindToLifecycle(this, Lifecycle(LifecycleState.Resumed),
            CaptureConfiguration(cameraCases, rearCamera = false))
        runCurrent()
        assertEquals(listOf(false), factory.preparedCameras)
        session.startRecording(output("front.webm"), CaptureKind.VIDEO_NOTE)
        assertEquals(listOf(false, false), factory.preparedCameras)
        session.finishRecording()
        session.switchCamera(true)
        assertEquals(listOf(false, false, false, true), factory.preparedCameras)
        session.shutdown()
    }
}

private class Devices(override val captureCapabilities: CaptureCapabilities = CaptureCapabilities(true, true, true, true, true, true)) : CaptureFactory {
    val events = mutableListOf<String>()
    val previews = mutableListOf<Preview>()
    val recordings = mutableListOf<Recording>()
    val preparedCameras = mutableListOf<Boolean>()
    var openDevices = 0
    var maxOpenDevices = 0
    var permission: CompletableDeferred<Unit>? = null
    var releaseGate: CompletableDeferred<Unit>? = null
    var permissionFailure = false
    var failCamera = false
    override suspend fun prepareCapture(camera: Boolean, audio: Boolean, rearCamera: Boolean) {
        events += "permission:$camera:$audio"
        if (camera) preparedCameras += rearCamera
        permission?.await()
        if (permissionFailure) throw IllegalArgumentException("Permission denied")
    }
    private fun opened() { openDevices++; maxOpenDevices = maxOf(maxOpenDevices, openDevices) }
    override fun camera(rear: Boolean): CameraPreview {
        if (failCamera) error("Camera unavailable")
        events += "preview:$rear"
        opened()
        return Preview { releaseGate?.await(); events += "preview-close"; openDevices-- }.also(previews::add)
    }
    override suspend fun jpeg(frame: VideoFrame): ByteArray = frame.rgba.copyOf()
    override fun record(output: CaptureOutput, request: CaptureRequest): CaptureRecording {
        events += "record:${request.kind}"
        check(openDevices == 0) { "Concurrent native device owners" }
        opened()
        return Recording(output.path) { events += "record-close"; openDevices-- }.also(recordings::add)
    }
}
private class Preview(private val release: suspend () -> Unit) : CameraPreview {
    override val frame = MutableStateFlow<VideoFrame?>(null)
    override val error = MutableStateFlow<String?>(null)
    var closes = 0
    override suspend fun closeAndJoin() { if (closes == 0) { closes++; frame.value = null; release() } }
}
private class Recording(private val path: String, private val release: () -> Unit) : CaptureRecording {
    override val progress = MutableStateFlow(ClipProgress())
    override val frame = MutableStateFlow<VideoFrame?>(null)
    var closes = 0
    override suspend fun finish(): RecordedClip = RecordedClip(path, "video/webm", progress.value.durationMs, emptyList()).also { closeAndJoin() }
    override fun pause(paused: Boolean) {}
    override suspend fun closeAndJoin() { if (closes == 0) { closes++; frame.value = null; release() } }
}
