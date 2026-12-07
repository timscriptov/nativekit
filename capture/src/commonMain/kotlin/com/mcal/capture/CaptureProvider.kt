package com.mcal.capture

import com.mcal.lifecycle.Lifecycle
import com.mcal.lifecycle.LifecycleState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.CoroutineContext

/** One device owner. Rebinding waits for the previous binding to release camera and microphone. */
public class CaptureProvider(private val factory: CaptureFactory) {
    private val gate = Mutex()
    private var current: CaptureSession? = null
    public val capabilities: CaptureCapabilities get() = factory.captureCapabilities

    /** File suffix for this host's recording container, without the leading dot. */
    public fun recordingExtension(kind: CaptureKind): String = factory.recordingExtension(kind)

    /**
     * The scope must have a Job and the dispatcher required by the system backend.
     * Destruction/cancellation releases devices. Backgrounding cancels an unfinished recording;
     * returning restores preview, never silently restarts a microphone recording.
     */
    public suspend fun bindToLifecycle(
        scope: CoroutineScope,
        lifecycle: Lifecycle,
        configuration: CaptureConfiguration,
    ): CaptureSession = gate.withLock {
        requireNotNull(scope.coroutineContext[Job]) { "Capture needs an owning Job" }
        check(scope.isActive && lifecycle.state.value != LifecycleState.Destroyed) { "Capture owner is destroyed" }
        val config = configuration.copy(useCases = configuration.useCases.toSet())
        validate(config)
        current?.shutdown()
        currentCoroutineContext().ensureActive()
        CaptureSession(factory, scope, lifecycle, config).also { current = it }
    }

    public suspend fun unbindAll(): Unit = gate.withLock {
        current?.shutdown()
        current = null
    }

    private fun validate(config: CaptureConfiguration) {
        val caps = capabilities
        for (useCase in config.useCases) {
            val supported = when (useCase) {
                CaptureUseCase.Preview, CaptureUseCase.ImageAnalysis -> caps.photo || caps.video
                CaptureUseCase.ImageCapture -> caps.photo
                CaptureUseCase.VideoCapture -> caps.video && caps.audio
                CaptureUseCase.AudioCapture -> caps.audio
            }
            if (!supported) throw CaptureException(CaptureErrorCode.Unsupported, "$useCase is unavailable")
        }
    }
}

public class CaptureSession internal constructor(
    private val factory: CaptureFactory,
    parent: CoroutineScope,
    private val lifecycle: Lifecycle,
    private val config: CaptureConfiguration,
) {
    private val ownerContext: CoroutineContext = parent.coroutineContext.minusKey(Job)
    private val job = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(ownerContext + job)
    private val gate = Mutex()
    private val mutableState = MutableStateFlow(CaptureState(rearCamera = config.rearCamera))
    public val state: StateFlow<CaptureState> = mutableState.asStateFlow()
    private val mutableFrames = MutableStateFlow<VideoFrame?>(null)
    public val frames: StateFlow<VideoFrame?> = mutableFrames.asStateFlow()
    private var preview: CameraPreview? = null
    private var recording: CaptureRecording? = null
    private var recordingKind: CaptureKind? = null
    private val observers = mutableListOf<Job>()
    private var activeScope: CoroutineScope? = null
    private var closed = false
    private val visual: Boolean get() = config.useCases.any { it != CaptureUseCase.AudioCapture }

    // Enter the finally block even if the parent is cancelled before the first dispatch.
    // Device access still checks cancellation after switching to the backend dispatcher.
    @OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)
    private val owner = scope.launch(start = CoroutineStart.ATOMIC) {
        try {
            lifecycle.repeatOn(config.minimumActiveState) {
                supervisorScope {
                    val activeOwner = this
                    try {
                        locked {
                            activeScope = activeOwner
                            try {
                                checkActive()
                                if (visual) openPreview() else update(CapturePhase.Ready)
                            } catch (e: CancellationException) { throw e }
                            catch (e: Throwable) { release(CapturePhase.Failed, e.asCaptureError()) }
                        }
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) {
                            locked {
                                activeScope = null
                                val interrupted = recording != null
                                release(CapturePhase.Suspended, if (interrupted)
                                    CaptureError(CaptureErrorCode.Interrupted, "Recording interrupted by its owner") else state.value.error)
                            }
                        }
                    }
                }
            }
        } finally {
            withContext(NonCancellable) { locked { closed = true; release(CapturePhase.Closed, state.value.error) } }
            job.cancel()
        }
    }

    /** Waits for permission work and device teardown; idempotent. */
    public suspend fun shutdown() { owner.cancelAndJoin() }

    /** Uses an owned frame and returns encoded bytes; the source image/file is never changed. */
    public suspend fun takePhoto(): ByteArray = operate {
        requireUseCase(CaptureUseCase.ImageCapture)
        checkReady()
        val frame = mutableFrames.value ?: throw CaptureException(CaptureErrorCode.Inactive, "Camera has no frame yet")
        val result = factory.jpeg(frame)
        checkActive()
        require(result.isNotEmpty()) { "Image encoder returned no data" }
        result
    }

    public suspend fun startRecording(output: CaptureOutput, kind: CaptureKind): Unit = operate {
        requireUseCase(if (kind == CaptureKind.VOICE) CaptureUseCase.AudioCapture else CaptureUseCase.VideoCapture)
        checkReady()
        // Request permission before tearing down a working preview. A rejected prompt keeps it usable.
        factory.prepareCapture(camera = kind != CaptureKind.VOICE, audio = true, rearCamera = state.value.rearCamera)
        checkActive()
        try {
            stopObservers()
            closePreview()
            checkActive()
            mutableFrames.value = null
            val clip = factory.record(output, CaptureRequest(kind, state.value.rearCamera))
            recording = clip
            recordingKind = kind
            update(CapturePhase.Recording, progress = ClipProgress(), error = null)
            observe(clip)
        } catch (e: Throwable) {
            release(CapturePhase.Failed, e.asCaptureError())
            throw e
        }
    }

    public suspend fun pauseRecording(paused: Boolean): Unit = operate {
        checkActive()
        val clip = recording ?: throw CaptureException(CaptureErrorCode.Inactive, "No recording")
        val caps = factory.captureCapabilities
        if (!caps.pause || recordingKind != CaptureKind.VOICE && !caps.videoPause)
            throw CaptureException(CaptureErrorCode.Unsupported, "Recording pause is unavailable")
        if ((state.value.phase == CapturePhase.Paused) == paused) return@operate
        try {
            clip.pause(paused)
            update(if (paused) CapturePhase.Paused else CapturePhase.Recording)
        } catch (e: Throwable) { release(CapturePhase.Failed, e.asCaptureError()); throw e }
    }

    public suspend fun finishRecording(): RecordedClip = operate {
        checkActive()
        val clip = recording ?: throw CaptureException(CaptureErrorCode.Inactive, "No recording")
        stopObservers()
        try {
            val result = clip.finish()
            recording = null
            recordingKind = null
            // A backend must make close idempotent even when finish already released the device.
            withContext(NonCancellable) { clip.closeAndJoin() }
            mutableFrames.value = null
            checkActive()
            if (visual) {
                // A successfully finalized file remains valid even when reopening the camera fails.
                try { openPreview() }
                catch (e: CancellationException) { throw e }
                catch (e: Throwable) { release(CapturePhase.Failed, e.asCaptureError()) }
            } else update(CapturePhase.Ready, progress = ClipProgress(), error = null)
            result
        } catch (e: Throwable) { release(CapturePhase.Failed, e.asCaptureError()); throw e }
    }

    public suspend fun switchCamera(rear: Boolean): Unit = operate {
        checkReady()
        if (!visual || !factory.captureCapabilities.flip)
            throw CaptureException(CaptureErrorCode.Unsupported, "Switching cameras is unavailable")
        if (state.value.rearCamera == rear) return@operate
        try {
            stopObservers()
            closePreview()
            mutableFrames.value = null
            mutableState.value = state.value.copy(rearCamera = rear)
            openPreview()
        }
        catch (e: Throwable) { release(CapturePhase.Failed, e.asCaptureError()); throw e }
    }

    /** Explicit recovery after device loss. Does not restart an interrupted recording. */
    public suspend fun retry(): Unit = operate {
        checkActive()
        check(recording == null) { "Stop the recording before retrying capture" }
        if (state.value.phase == CapturePhase.Ready) return@operate
        release(CapturePhase.Opening, null)
        try {
            if (visual) openPreview() else update(CapturePhase.Ready, error = null)
        } catch (e: Throwable) { release(CapturePhase.Failed, e.asCaptureError()); throw e }
    }

    /** Latest-frame policy: a newer frame or owner suspension cancels obsolete analysis. */
    public suspend fun analyze(analyzer: suspend (VideoFrame) -> Unit) {
        requireUseCase(CaptureUseCase.ImageAnalysis)
        combine(frames, state) { frame, value -> frame to value.phase }
            .takeWhile { it.second != CapturePhase.Closed }
            .collectLatest { (frame, phase) ->
                if (frame != null && phase in setOf(CapturePhase.Ready, CapturePhase.Recording, CapturePhase.Paused)) analyzer(frame)
            }
    }

    private suspend fun openPreview() {
        update(CapturePhase.Opening, progress = ClipProgress())
        factory.prepareCapture(camera = true, audio = false, rearCamera = state.value.rearCamera)
        checkActive()
        val camera = factory.camera(state.value.rearCamera)
        preview = camera
        update(CapturePhase.Ready)
        observers += scope.launch {
            camera.frame.collect { frame -> locked { if (preview === camera && active()) mutableFrames.value = frame } }
        }
        observers += scope.launch {
            camera.error.collect { error -> if (error != null) locked {
                if (preview === camera) release(CapturePhase.Failed, CaptureError(CaptureErrorCode.Device, error))
            } }
        }
    }

    private fun observe(clip: CaptureRecording) {
        observers += scope.launch {
            clip.frame.collect { frame -> locked { if (recording === clip && active()) mutableFrames.value = frame } }
        }
        observers += scope.launch {
            clip.progress.collect { progress -> locked { if (recording === clip && active()) {
                if (progress.error != null || progress.finished) {
                    release(CapturePhase.Failed, CaptureError(CaptureErrorCode.Device, progress.error ?: "Device stopped recording"))
                } else mutableState.value = state.value.copy(progress = progress)
            } } }
        }
    }

    private fun stopObservers() { observers.forEach(Job::cancel); observers.clear() }
    private suspend fun closePreview() {
        val old = preview; preview = null
        withContext(NonCancellable) { old?.closeAndJoin() }
    }
    private suspend fun release(phase: CapturePhase, error: CaptureError?) = withContext(NonCancellable) {
        stopObservers()
        val oldRecording = recording; recording = null; recordingKind = null
        var failure = error
        try { oldRecording?.closeAndJoin() } catch (e: Throwable) { failure = e.asCaptureError() }
        try { closePreview() } catch (e: Throwable) { failure = e.asCaptureError() }
        mutableFrames.value = null
        update(phase, progress = ClipProgress(), error = failure)
    }
    private fun update(phase: CapturePhase, progress: ClipProgress = state.value.progress, error: CaptureError? = state.value.error) {
        mutableState.value = state.value.copy(phase = phase, progress = progress, error = error)
    }
    private fun active(): Boolean = !closed && job.isActive && lifecycle.state.value.isAtLeast(config.minimumActiveState)
    private suspend fun checkActive() {
        currentCoroutineContext().ensureActive()
        if (!active()) throw CaptureException(CaptureErrorCode.Inactive, "Capture owner is inactive")
    }
    private suspend fun checkReady() {
        checkActive()
        if (state.value.phase != CapturePhase.Ready) throw CaptureException(CaptureErrorCode.Inactive, "Capture is not ready")
    }
    private fun requireUseCase(useCase: CaptureUseCase) {
        if (useCase !in config.useCases) throw CaptureException(CaptureErrorCode.Unsupported, "$useCase is not bound")
    }
    private suspend fun <T> locked(block: suspend () -> T): T = withContext(ownerContext) { gate.withLock { block() } }
    private suspend fun <T> operate(block: suspend () -> T): T = withContext(ownerContext) {
        // A public caller does not become the lifetime owner of a permission prompt or device operation.
        val operation = gate.withLock {
            checkActive()
            val active = activeScope ?: throw CaptureException(CaptureErrorCode.Inactive, "Capture is not active")
            active.async(start = CoroutineStart.LAZY) { locked(block) }
        }
        try { operation.await() } finally { operation.cancel() }
    }
}

private fun Throwable.asCaptureError(): CaptureError = CaptureError(
    when (this) { is CaptureException -> code; is CancellationException -> CaptureErrorCode.Interrupted; else -> CaptureErrorCode.Device },
    if (this is CancellationException) "Capture operation was cancelled" else message ?: "Capture failed",
    (this as? CaptureFailure)?.platformCode,
)
