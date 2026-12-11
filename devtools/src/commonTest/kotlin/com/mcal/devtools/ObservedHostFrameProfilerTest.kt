@file:OptIn(com.mcal.ui.InternalUiApi::class)

package com.mcal.devtools

import com.mcal.rhi.GraphicsCacheDiagnostics
import com.mcal.rhi.GraphicsDiagnostics
import com.mcal.ui.geometry.UiInsets
import com.mcal.ui.geometry.UiRect
import com.mcal.ui.render.UiCanvas
import com.mcal.ui.runtime.UiHostFrameObservation
import com.mcal.ui.runtime.UiHostFrameObserver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class ObservedHostFrameProfilerTest {
    private class Metrics(private val images: Int) : GraphicsDiagnostics {
        var queries = 0
        override fun cacheDiagnostics(): GraphicsCacheDiagnostics {
            queries++; return GraphicsCacheDiagnostics(images, 128, 1, 256, 10, 3)
        }
    }

    @Test fun observesRealScenePhasesInsetsIdleAndRecoveredGraphicsWithoutDrivingWork() = runTest {
        val preview = PreviewHarness.createWithScope(this, 240f, 160f) { Text("observed") }
        val ticks = ArrayDeque(listOf(0L, 0L, 11L, 111L, 118L, 168L, 200L, 225L, 300L, 310L, 317L, 330L))
        val profiler = FrameProfiler(2) { ticks.removeFirst() }
        val oldGraphics = Metrics(1); val newGraphics = Metrics(2)
        var graphics = oldGraphics
        val handle = profiler.observe(preview.scene, graphics = { graphics })
        try {
            assertEquals("host result", preview.scene.withHostFrame {
                preview.scene.prepare(240f, 160f, UiInsets(10f, 20f, 30f, 40f))
                assertTrue(preview.scene.semantics().isNotEmpty()) // actual host accessibility boundary
                preview.scene.draw(preview.canvas, .016f)
                graphics = newGraphics // replace a device before host presentation returns
                "host result"
            })
            val first = profiler.hostSnapshot().single()
            assertEquals(11L, first.timings.prepareNanos); assertEquals(7L, first.timings.drawNanos)
            assertEquals(168L, first.hostNanos)
            assertEquals(1L, first.timings.compositions); assertEquals(1L, first.timings.layouts); assertEquals(1L, first.timings.draws)
            assertEquals(UiRect(10f, 20f, 200f, 100f), assertIs<PreviewCommand.PushClip>(preview.canvas.snapshot().first()).bounds)
            assertEquals(0, oldGraphics.queries); assertEquals(1, newGraphics.queries)
            assertEquals(2, first.graphics?.cachedImages)
            assertNull(preview.scene.withHostFrame { null })
            val idle = profiler.hostSnapshot().last()
            assertEquals(25L, idle.hostNanos); assertFalse(idle.drawn)
            assertEquals(0L, idle.timings.prepareNanos); assertEquals(0L, idle.timings.drawNanos)
            assertEquals(1L, preview.scene.drawCount)
            preview.scene.invalidate()
            preview.scene.withHostFrame { preview.scene.draw(preview.canvas) }
            val drawn = profiler.hostSnapshot().last()
            assertEquals(0L, drawn.timings.prepareNanos, "Internal prepareInput must belong to draw timing")
            assertEquals(7L, drawn.timings.drawNanos); assertEquals(30L, drawn.hostNanos)
            assertEquals(1L, drawn.timings.compositions); assertEquals(1L, drawn.timings.draws)
            assertEquals(listOf(idle, drawn), profiler.hostSnapshot())
            assertTrue(ticks.isEmpty())
            handle.close(); handle.close()
            preview.scene.withHostFrame { preview.scene.prepare(240f, 160f) }
            assertEquals(2, profiler.snapshot().size)
        } finally { handle.close(); profiler.close(); preview.closeAndJoin() }
    }

    @Test fun originalHostExceptionsAbortObservationsWithoutDetachingTheHealthyProfiler() = runTest {
        val preview = PreviewHarness.createWithScope(this, 120f, 80f) { Text("observed") }
        var now = 0L
        val profiler = FrameProfiler(4) { now++ }
        val failures = mutableListOf<Throwable>()
        val handle = profiler.observe(preview.scene, onFailure = failures::add)
        var operations = 0
        try {
            val failure = IllegalStateException("presentation failed")
            assertSame(failure, assertFailsWith<IllegalStateException> {
                preview.scene.withHostFrame {
                    operations++; preview.scene.prepare(120f, 80f); preview.scene.draw(preview.canvas); throw failure
                }
            })
            assertEquals(1, operations); assertTrue(profiler.hostSnapshot().isEmpty()); assertTrue(failures.isEmpty())
            assertFailsWith<IllegalArgumentException> { preview.scene.withHostFrame { preview.scene.prepare(-1f, 80f) } }
            assertTrue(profiler.hostSnapshot().isEmpty()); assertTrue(failures.isEmpty())
            val cancelled = CancellationException("host cancelled")
            assertSame(cancelled, assertFailsWith<CancellationException> { preview.scene.withHostFrame { throw cancelled } })
            assertTrue(profiler.hostSnapshot().isEmpty()); assertTrue(failures.isEmpty())
            preview.scene.withHostFrame {}
            assertEquals(1, profiler.hostSnapshot().size)
            assertEquals(1L, preview.scene.compositionCount); assertEquals(1L, preview.scene.drawCount)
        } finally { handle.close(); profiler.close(); preview.closeAndJoin() }
    }

    @Test fun failingProviderPreservesReporterAndOnlyDetachesItsOwnRegistration() = runTest {
        val preview = PreviewHarness.createWithScope(this, 120f, 80f) { Text("observed") }
        var now = 0L
        val profiler = FrameProfiler(4) { now++ }
        val providerFailure = IllegalStateException("graphics unavailable")
        val failures = mutableListOf<Throwable>()
        var providerCalls = 0
        lateinit var old: AutoCloseable
        old = profiler.observe(preview.scene, graphics = { providerCalls++; old.close(); throw providerFailure }, onFailure = {
            failures.add(it); throw IllegalArgumentException("reporter failed")
        })
        try {
            assertEquals(7, preview.scene.withHostFrame { preview.scene.prepare(120f, 80f); 7 })
            assertSame(providerFailure, failures.single()); assertTrue(profiler.snapshot().isEmpty())
            preview.scene.withHostFrame {}
            assertEquals(1, providerCalls)
            val current = profiler.observe(preview.scene)
            old.close()
            preview.scene.withHostFrame {}
            assertEquals(1, profiler.snapshot().size)
            current.close()
        } finally { old.close(); profiler.close(); preview.closeAndJoin() }
    }

    @Test fun idleSceneCloseReleasesAttachmentsAndProfilerCloseAbortsAnInflightObservation() = runTest {
        var now = 0L
        val profiler = FrameProfiler(2) { now++ }
        try {
            // No frame callback can help this cleanup: every scene closes while idle.
            repeat(17) {
                val preview = PreviewHarness.createWithScope(this, 120f, 80f) { Text("idle") }
                profiler.observe(preview.scene)
                preview.closeAndJoin()
            }
            val preview = PreviewHarness.createWithScope(this, 120f, 80f) { Text("active") }
            var finishes = 0; var detached = 0
            val handle = profiler.observe(preview.scene)
            val other = preview.scene.observeHostFrames(object : UiHostFrameObserver {
                override fun beginFrame(scene: com.mcal.ui.runtime.UiScene): UiHostFrameObservation = object : UiHostFrameObservation {
                    override fun onFrameFinished() { finishes++ }
                    override fun close() {}
                }
                override fun onDetached(scene: com.mcal.ui.runtime.UiScene) { detached++ }
            })
            try {
                val canvas = object : UiCanvas by preview.canvas {
                    override fun pushClip(rect: UiRect) { profiler.close(); preview.canvas.pushClip(rect) }
                }
                preview.scene.withHostFrame { preview.scene.prepare(120f, 80f); preview.scene.draw(canvas) }
                assertEquals(1, finishes, "Closing one profiler must not detach other host observers")
                assertEquals(1L, preview.scene.drawCount)
                assertFailsWith<IllegalStateException> { profiler.snapshot() }
                handle.close(); profiler.close()
                preview.frame()
                assertEquals(2L, preview.scene.drawCount, "Profiler must not close its borrowed scene")
                preview.closeAndJoin()
                assertEquals(1, detached)
                other.close(); assertEquals(1, detached)
            } finally { other.close(); handle.close(); preview.closeAndJoin() }
        } finally { profiler.close() }
    }
}
