@file:OptIn(com.mcal.ui.InternalUiApi::class)

package com.mcal.devtools

import com.mcal.rhi.GraphicsCacheDiagnostics
import com.mcal.rhi.GraphicsDiagnostics
import com.mcal.ui.Modifier
import com.mcal.ui.geometry.UiInsets
import com.mcal.ui.geometry.UiRect
import com.mcal.ui.platform.testTag
import com.mcal.ui.runtime.mutableStateOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class HostFrameProfilerTest {
    private class CacheMetrics : GraphicsDiagnostics {
        var queries = 0
        val value = GraphicsCacheDiagnostics(2, 128, 1, 256, 10, 3)
        override fun cacheDiagnostics(): GraphicsCacheDiagnostics { queries++; return value }
    }

    @Test fun splitHostFramesMeasureExistingWorkInsetsSkippedDrawAndBoundedCacheHistory() = runTest {
        val text = mutableStateOf("first")
        val preview = PreviewHarness.createWithScope(this, 240f, 160f) {
            Button({}, Modifier.width(80f).height(32f).testTag("button")) { Text(text.value) }
        }
        var now = 0L
        val profiler = FrameProfiler(2) { now }
        val graphics = CacheMetrics()
        val insets = UiInsets(10f, 20f, 30f, 40f)
        try {
            val first = profiler.beginFrame(preview.scene, graphics)
            try {
                assertEquals("prepared", first.prepare {
                    preview.scene.prepare(240f, 160f, insets); now += 11; "prepared"
                })
                // The host can publish semantics/accessibility between phases. This time is neither
                // preparation nor draw time, and the profiler must not prepare/draw a second time.
                assertTrue(preview.scene.semantics().any { it.key == "button" })
                now += 100
                first.draw { preview.scene.draw(preview.canvas, .016f); now += 7 }
                now += 50 // host presentation lies outside CPU draw timing
                assertEquals(0, graphics.queries)
                val sample = first.finish()
                assertEquals(11L, sample.timings.prepareNanos)
                assertEquals(7L, sample.timings.drawNanos)
                assertEquals(168L, sample.hostNanos)
                assertEquals(1L, sample.timings.compositions)
                assertEquals(1L, sample.timings.layouts)
                assertEquals(1L, sample.timings.draws)
                assertTrue(sample.drawn)
                assertEquals(graphics.value, sample.graphics); assertEquals(1, graphics.queries)
                assertEquals(1L, preview.scene.compositionCount)
                assertEquals(1L, preview.scene.layoutCount); assertEquals(1L, preview.scene.drawCount)
                assertEquals(UiRect(10f, 20f, 200f, 100f), assertIs<PreviewCommand.PushClip>(preview.canvas.snapshot().first()).bounds)
                assertFailsWith<IllegalStateException> { first.finish() }
            } finally { first.close() }

            val second = profiler.beginFrame(preview.scene)
            val idle = try {
                second.prepare { preview.scene.prepare(240f, 160f, insets); now += 3 }
                second.finish()
            } finally { second.close() }
            assertFalse(idle.drawn); assertNull(idle.graphics)
            assertEquals(3L, idle.timings.prepareNanos); assertEquals(0L, idle.timings.drawNanos)
            assertEquals(0L, idle.timings.compositions); assertEquals(0L, idle.timings.subtreeCompositions)
            assertEquals(0L, idle.timings.layouts); assertEquals(0L, idle.timings.draws)
            assertEquals(1L, preview.scene.drawCount, "Skipping host draw must not invoke a hidden profiler draw")

            text.value = "changed"
            val third = profiler.beginFrame(preview.scene)
            val changed = try {
                third.prepare { preview.scene.prepare(240f, 160f, insets); now += 2 }
                third.draw { preview.scene.draw(preview.canvas, .016f); now += 6 }
                third.finish()
            } finally { third.close() }
            assertTrue(changed.timings.compositions + changed.timings.subtreeCompositions > 0)
            assertEquals(1L, changed.timings.draws)
            assertEquals(listOf(idle, changed), profiler.hostSnapshot())
            assertEquals(listOf(idle.timings, changed.timings), profiler.snapshot())
            assertEquals(1, graphics.queries, "Absent capabilities must remain unavailable")
        } finally { profiler.close(); preview.closeAndJoin() }
    }

    @Test fun existingFrameConvenienceKeepsItsElapsedPositionAndAddsAnInsetsOverload() = runTest {
        val preview = PreviewHarness.createWithScope(this, 120f, 80f) { Text("profile") }
        val profiler = FrameProfiler()
        try {
            // Original source signatures: omitted elapsed time and a positional fifth Float.
            profiler.frame(preview.scene, preview.canvas, 120f, 80f)
            assertEquals(UiRect(0f, 0f, 120f, 80f), assertIs<PreviewCommand.PushClip>(preview.canvas.snapshot().first()).bounds)
            preview.canvas.clear()
            profiler.frame(preview.scene, preview.canvas, 120f, 80f, .02f)
            assertEquals(2L, preview.scene.drawCount)
            preview.canvas.clear()
            profiler.frame(preview.scene, preview.canvas, 120f, 80f, UiInsets(5f, 7f, 9f, 11f), elapsedSeconds = .01f)
            assertEquals(UiRect(5f, 7f, 106f, 62f), assertIs<PreviewCommand.PushClip>(preview.canvas.snapshot().first()).bounds)
            assertEquals(3, profiler.snapshot().size)
            assertNull(HostFrameSample(profiler.snapshot().last(), true, null).hostNanos)
        } finally { profiler.close(); preview.closeAndJoin() }
    }

    @Test fun errorsCancellationAndAbandonedHostFramesNeverPublishPartialSamples() = runTest {
        val preview = PreviewHarness.createWithScope(this, 120f, 80f) { Text("profile") }
        val profiler = FrameProfiler()
        val graphics = CacheMetrics()
        try {
            val good = profiler.beginFrame(preview.scene)
            val baseline = try { good.prepare { preview.scene.prepare(120f, 80f) }; good.finish() } finally { good.close() }

            val cancellation = CancellationException("host preparation cancelled")
            val cancelled = profiler.beginFrame(preview.scene, graphics)
            assertSame(cancellation, assertFailsWith<CancellationException> { cancelled.prepare { throw cancellation } })
            assertFailsWith<IllegalStateException> { cancelled.finish() }
            cancelled.close()

            val drawFailure = IllegalStateException("host draw failed")
            val failed = profiler.beginFrame(preview.scene, graphics)
            failed.prepare { preview.scene.prepare(120f, 80f) }
            assertSame(drawFailure, assertFailsWith<IllegalStateException> { failed.draw { throw drawFailure } })
            assertFailsWith<IllegalStateException> { failed.finish() }
            failed.close()

            val wrongOrder = profiler.beginFrame(preview.scene, graphics)
            assertFailsWith<IllegalStateException> { wrongOrder.draw {} }
            assertFailsWith<IllegalStateException> { wrongOrder.finish() }
            val incomplete = profiler.beginFrame(preview.scene, graphics)
            assertFailsWith<IllegalStateException> { profiler.beginFrame(preview.scene) }
            assertFailsWith<IllegalStateException> { incomplete.finish() }
            assertFailsWith<IllegalStateException> { incomplete.prepare {} }
            val abandoned = profiler.beginFrame(preview.scene, graphics)
            abandoned.prepare { preview.scene.prepare(120f, 80f) }
            abandoned.draw { preview.scene.draw(preview.canvas, .016f) }
            // A present/host failure outside timed closures is reported by discarding this session.
            abandoned.cancel(); abandoned.close()
            assertFailsWith<IllegalStateException> { abandoned.finish() }
            assertEquals(0, graphics.queries)
            assertEquals(listOf(baseline), profiler.hostSnapshot())

            val cacheFailure = IllegalArgumentException("graphics owner unavailable")
            val unavailable = profiler.beginFrame(preview.scene, object : GraphicsDiagnostics {
                override fun cacheDiagnostics(): GraphicsCacheDiagnostics = throw cacheFailure
            })
            unavailable.prepare { preview.scene.prepare(120f, 80f) }
            assertSame(cacheFailure, assertFailsWith<IllegalArgumentException> { unavailable.finish() })
            unavailable.close()
            assertEquals(listOf(baseline), profiler.hostSnapshot())
            // Every failure releases the sole unfinished slot; a later actual host frame still works.
            val recovered = profiler.beginFrame(preview.scene)
            try { recovered.prepare { preview.scene.prepare(120f, 80f) }; recovered.finish() } finally { recovered.close() }
            assertEquals(2, profiler.snapshot().size)
        } finally { profiler.close(); preview.closeAndJoin() }
    }

    @Test fun closeAbortsTheBorrowedFrameEvenDuringAHostPhaseWithoutClosingTheScene() = runTest {
        val preview = PreviewHarness.createWithScope(this, 120f, 80f) { Text("profile") }
        val profiler = FrameProfiler()
        val graphics = CacheMetrics()
        try {
            val active = profiler.beginFrame(preview.scene, graphics)
            active.prepare {
                preview.scene.prepare(120f, 80f)
                profiler.close()
            }
            active.close(); profiler.close()
            assertFailsWith<IllegalStateException> { active.draw {} }
            assertFailsWith<IllegalStateException> { active.finish() }
            assertFailsWith<IllegalStateException> { profiler.beginFrame(preview.scene) }
            assertFailsWith<IllegalStateException> { profiler.snapshot() }
            assertFailsWith<IllegalStateException> { profiler.clear() }
            assertEquals(0, graphics.queries)
            preview.frame()
            assertEquals(1L, preview.scene.drawCount, "Profiler cleanup must not close a borrowed scene")
        } finally { profiler.close(); preview.closeAndJoin() }
    }
}
