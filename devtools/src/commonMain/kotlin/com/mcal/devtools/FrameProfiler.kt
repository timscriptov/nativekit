package com.mcal.devtools

import com.mcal.ui.render.UiCanvas
import com.mcal.ui.runtime.UiScene
import kotlin.time.TimeSource

public data class FrameSample(
    public val prepareNanos: Long, public val drawNanos: Long,
    public val compositions: Long, public val subtreeCompositions: Long,
    public val layouts: Long, public val draws: Long,
)
/** Bounded local wall-clock observations. GPU time and process memory are unavailable. */
public class FrameProfiler(private val maximumFrames: Int = 240) {
    init { require(maximumFrames in 1..4096) }
    private val samples = ArrayDeque<FrameSample>()
    public fun snapshot(): List<FrameSample> = samples.toList()
    public fun clear() { samples.clear() }
    public fun frame(scene: UiScene, canvas: UiCanvas, width: Float, height: Float, elapsedSeconds: Float = 1f / 60f): FrameSample {
        val composition = scene.compositionCount; val subtree = scene.subtreeCompositionCount
        val layouts = scene.layoutCount; val draws = scene.drawCount
        val start = TimeSource.Monotonic.markNow(); scene.prepare(width, height)
        val prepare = start.elapsedNow().inWholeNanoseconds.coerceAtLeast(0)
        val drawStart = TimeSource.Monotonic.markNow(); scene.draw(canvas, elapsedSeconds)
        val sample = FrameSample(prepare, drawStart.elapsedNow().inWholeNanoseconds.coerceAtLeast(0),
            (scene.compositionCount - composition).coerceAtLeast(0), (scene.subtreeCompositionCount - subtree).coerceAtLeast(0),
            (scene.layoutCount - layouts).coerceAtLeast(0), (scene.drawCount - draws).coerceAtLeast(0))
        if (samples.size == maximumFrames) samples.removeFirst()
        samples.addLast(sample)
        return sample
    }
}
