package com.mcal.devtools

import com.mcal.rhi.GraphicsCacheDiagnostics
import com.mcal.rhi.GraphicsDiagnostics
import com.mcal.ui.geometry.UiInsets
import com.mcal.ui.render.UiCanvas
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
) : AutoCloseable {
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
    private var closed = false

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
            check(!closed && !measuring && prepared) { "Cannot finish an incomplete or closed profiled frame" }
            val current = checkNotNull(scene)
            val sample = HostFrameSample(FrameSample(prepareNanos, drawNanos,
                (current.compositionCount - composition).coerceAtLeast(0), (current.subtreeCompositionCount - subtree).coerceAtLeast(0),
                (current.layoutCount - layouts).coerceAtLeast(0), (current.drawCount - draws).coerceAtLeast(0)),
                drawn, graphics?.cacheDiagnostics())
            profiler.complete(this, sample)
            return sample
        } finally { close() }
    }

    public fun cancel() { close() }
    override fun close() {
        if (closed) return
        closed = true
        scene = null; graphics = null
        profiler.release(this)
    }
}

private fun monotonicNanos(): () -> Long {
    val origin = TimeSource.Monotonic.markNow()
    return { origin.elapsedNow().inWholeNanoseconds.coerceAtLeast(0) }
}
