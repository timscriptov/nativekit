package com.mcal.devtools

import com.mcal.rhi.GraphicsCacheDiagnostics
import com.mcal.rhi.GraphicsDiagnostics
import com.mcal.ui.geometry.UiInsets
import com.mcal.ui.render.UiCanvas
import com.mcal.ui.runtime.UiHostFrameObservation
import com.mcal.ui.runtime.UiHostFrameObserver
import com.mcal.ui.runtime.UiScene
import kotlin.time.TimeSource

/** Monotonic elapsed time of synchronous host CPU work; includes scheduling/GC pauses inside it. */
public data class FrameSample(
    public val prepareNanos: Long, public val drawNanos: Long,
    public val compositions: Long, public val subtreeCompositions: Long,
    public val layouts: Long, public val draws: Long,
)

/** A completed CPU-side frame observation; it does not establish asynchronous GPU completion. */
public data class HostFrameSample(
    public val timings: FrameSample,
    public val drawn: Boolean,
    /** SDK retained cache accounting; neither physical VRAM nor process memory. */
    public val graphics: GraphicsCacheDiagnostics?,
    /** Whole host wall-clock interval, including accessibility/present; never GPU completion time. */
    public val hostNanos: Long? = null,
)

/**
 * Bounded local CPU wall-clock observations, confined to the scene's owning UI dispatcher.
 * [beginFrame] wraps existing host operations without driving the scene or presenting a frame.
 * A profiler borrows its scene/graphics capability; closing it never closes either host resource.
 */
public class FrameProfiler internal constructor(private val maximumFrames: Int, private val nowNanos: () -> Long) : AutoCloseable {
    public constructor(maximumFrames: Int = 240) : this(maximumFrames, monotonicNanos())
    init { require(maximumFrames in 1..4096) }
    private val samples = ArrayDeque<HostFrameSample>()
    private var active: HostFrameSession? = null
    private val observations = LinkedHashSet<SceneObservation>()
    private var closed = false

    /** Source-compatible timing-only history. */
    public fun snapshot(): List<FrameSample> { check(!closed); return samples.map { it.timings } }
    public fun hostSnapshot(): List<HostFrameSample> { check(!closed); return samples.toList() }
    public fun clear() { check(!closed); samples.clear() }

    /**
     * At most one unfinished frame may retain a borrowed scene/capability. Use try/finally or use
     * to close the session if host work outside prepare/draw fails (for example present()).
     * Pass `device as? GraphicsDiagnostics`; an unsupported capability stays null.
     */
    public fun beginFrame(scene: UiScene, graphics: GraphicsDiagnostics? = null): HostFrameSession {
        check(!closed) { "Frame profiler is closed" }
        check(active == null) { "Finish or cancel the previous profiled frame" }
        return HostFrameSession(this, scene, graphics, nowNanos).also { active = it }
    }

    /**
     * Observe actual SDK host frames without driving a scene. Prefer one profiler per scene/UI
     * owner. Resolve optional cache accounting at successful frame completion so a host's current
     * graphics device can change during recovery. Close the returned handle or this profiler.
     */
    public fun observe(scene: UiScene, graphics: () -> GraphicsDiagnostics? = { null }, onFailure: (Throwable) -> Unit = {}): AutoCloseable {
        check(!closed) { "Frame profiler is closed" }
        check(observations.size < 16) { "Too many observed scenes" }
        val observation = SceneObservation(this, graphics, onFailure)
        observations.add(observation)
        try { observation.attach(scene) }
        catch (error: Throwable) { observation.close(); throw error }
        return observation
    }

    private class SceneObservation(
        private var profiler: FrameProfiler?,
        private var graphics: (() -> GraphicsDiagnostics?)?,
        private var onFailure: ((Throwable) -> Unit)?,
    ) : UiHostFrameObserver, AutoCloseable {
        private var registration: AutoCloseable? = null
        fun attach(scene: UiScene) {
            // Capture the original reporter in the registration, including an in-flight notification
            // that detaches this attachment before subsequently throwing.
            val callback = onFailure
            registration = scene.observeHostFrames(this) { error -> close(); callback?.invoke(error) }
        }
        override fun onDetached(scene: UiScene) { close() }
        override fun beginFrame(scene: UiScene): UiHostFrameObservation {
            val owner = checkNotNull(profiler)
            check(!owner.closed && owner.active == null) { "A profiled frame is already active" }
            val frame = HostFrameSession(owner, scene, null, owner.nowNanos, automatic = true, initialGraphicsProvider = graphics)
            owner.active = frame
            return ProfiledObservation(frame)
        }
        override fun close() {
            val owner = profiler ?: return
            profiler = null; graphics = null; onFailure = null
            owner.observations.remove(this)
            val handle = registration; registration = null
            handle?.close()
        }
    }
    private class ProfiledObservation(frame: HostFrameSession) : UiHostFrameObservation {
        private var frame: HostFrameSession? = frame
        override fun onPrepareStart() { frame?.startObservedPhase(true) }
        override fun onPrepareEnd() { frame?.endObservedPhase(true) }
        override fun onDrawStart() { frame?.startObservedPhase(false) }
        override fun onDrawEnd() { frame?.endObservedPhase(false) }
        override fun onFrameFinished() { frame?.finish() }
        override fun close() { val current = frame; frame = null; current?.close() }
    }

    internal fun complete(frame: HostFrameSession, sample: HostFrameSample) {
        check(!closed && active === frame)
        if (samples.size == maximumFrames) samples.removeFirst()
        samples.addLast(sample)
        active = null
    }
    internal fun release(frame: HostFrameSession) { if (active === frame) active = null }

    /** Existing frame-driving convenience API, including its positional elapsedSeconds argument. */
    public fun frame(scene: UiScene, canvas: UiCanvas, width: Float, height: Float, elapsedSeconds: Float = 1f / 60f): FrameSample =
        frame(scene, canvas, width, height, UiInsets(), elapsedSeconds)

    /** Insets-aware convenience API. Real hosts can instead wrap their own split operations. */
    public fun frame(scene: UiScene, canvas: UiCanvas, width: Float, height: Float, insets: UiInsets, elapsedSeconds: Float = 1f / 60f): FrameSample {
        val frame = beginFrame(scene)
        return try {
            frame.prepare { scene.prepare(width, height, insets) }
            frame.draw { scene.draw(canvas, elapsedSeconds) }
            frame.finish().timings
        } finally { frame.close() }
    }

    override fun close() {
        if (closed) return
        closed = true
        for (observation in observations.toList()) observation.close()
        active?.close()
        samples.clear()
    }
}

/**
 * One host-owned frame: prepare once, optionally draw once, then finish after successful host
 * presentation. These synchronous closures run unchanged on the host UI dispatcher. Time outside
 * them, including GPU execution/present and accessibility publication, is not attributed to either.
 * Throwing (including cancellation) aborts the sample and rethrows the original exception.
 */
public class HostFrameSession internal constructor(
    private val profiler: FrameProfiler,
    initialScene: UiScene,
    initialGraphics: GraphicsDiagnostics?,
    private val nowNanos: () -> Long,
    private val automatic: Boolean = false,
    initialGraphicsProvider: (() -> GraphicsDiagnostics?)? = null,
) : AutoCloseable {
    private var graphicsProvider = initialGraphicsProvider
    private val hostStarted = nowNanos()
    private var scene: UiScene? = initialScene
    private var graphics: GraphicsDiagnostics? = initialGraphics
    private val composition = initialScene.compositionCount
    private val subtree = initialScene.subtreeCompositionCount
    private val layouts = initialScene.layoutCount
    private val draws = initialScene.drawCount
    private var prepareNanos = 0L
    private var drawNanos = 0L
    private var prepared = false
    private var drawn = false
    private var measuring = false
    private var observedPrepare = false
    private var observedStarted = 0L
    private var closed = false

    internal fun startObservedPhase(prepare: Boolean) {
        requirePhase(automatic && !closed && !measuring, "Invalid observed frame phase")
        observedStarted = nowNanos(); observedPrepare = prepare; measuring = true
    }
    internal fun endObservedPhase(prepare: Boolean) {
        requirePhase(automatic && !closed && measuring && observedPrepare == prepare, "Mismatched observed frame phase")
        val elapsed = (nowNanos() - observedStarted).coerceAtLeast(0)
        measuring = false
        if (prepare) { prepareNanos = saturatedNanos(prepareNanos, elapsed); prepared = true }
        else { drawNanos = saturatedNanos(drawNanos, elapsed); drawn = true }
    }

    public fun <T> prepare(operation: () -> T): T {
        requirePhase(!closed && !measuring && !prepared, "Prepare a profiled frame exactly once")
        return measure(operation) { prepareNanos = it; prepared = true }
    }
    public fun <T> draw(operation: () -> T): T {
        requirePhase(!closed && !measuring && prepared && !drawn, "Draw after prepare, at most once")
        return measure(operation) { drawNanos = it; drawn = true }
    }
    private fun requirePhase(valid: Boolean, message: String) {
        if (!valid) { close(); error(message) }
    }
    private fun <T> measure(operation: () -> T, recorded: (Long) -> Unit): T {
        measuring = true
        try {
            val start = nowNanos()
            val value = operation()
            if (!closed) recorded((nowNanos() - start).coerceAtLeast(0))
            return value
        } catch (error: Throwable) {
            close()
            throw error
        } finally { measuring = false }
    }

    /** Publish after synchronous host operations succeed; skipped draw and async GPU completion are distinct. */
    public fun finish(): HostFrameSample {
        try {
            check(!closed && !measuring && (prepared || automatic)) { "Cannot finish an incomplete or closed profiled frame" }
            val current = checkNotNull(scene)
            val cache = (graphicsProvider?.invoke() ?: graphics)?.cacheDiagnostics()
            val hostNanos = (nowNanos() - hostStarted).coerceAtLeast(0)
            val sample = HostFrameSample(FrameSample(prepareNanos, drawNanos,
                (current.compositionCount - composition).coerceAtLeast(0), (current.subtreeCompositionCount - subtree).coerceAtLeast(0),
                (current.layoutCount - layouts).coerceAtLeast(0), (current.drawCount - draws).coerceAtLeast(0)),
                drawn, cache, hostNanos)
            profiler.complete(this, sample)
            return sample
        } finally { close() }
    }

    public fun cancel() { close() }
    override fun close() {
        if (closed) return
        closed = true
        scene = null; graphics = null; graphicsProvider = null
        profiler.release(this)
    }
}

private fun monotonicNanos(): () -> Long {
    val origin = TimeSource.Monotonic.markNow()
    return { origin.elapsedNow().inWholeNanoseconds.coerceAtLeast(0) }
}

private fun saturatedNanos(first: Long, second: Long): Long =
    if (first > Long.MAX_VALUE - second) Long.MAX_VALUE else first + second
