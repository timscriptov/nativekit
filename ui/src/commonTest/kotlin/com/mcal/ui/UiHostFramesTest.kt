package com.mcal.ui

import com.mcal.ui.geometry.UiRect
import com.mcal.ui.render.UiCanvas
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.*
import com.mcal.ui.theme.UiTextStyle
import com.mcal.ui.widget.UiImage
import kotlin.test.*

class UiHostFramesTest {
    private class Canvas : UiCanvas {
        var failure: Throwable? = null
        override fun pushClip(rect: UiRect) { failure?.let { throw it } }
        override fun popClip() {}
        override fun roundRect(rect: UiRect, radius: Float, color: Int) {}
        override fun strokeRoundRect(rect: UiRect, radius: Float, width: Float, color: Int) {}
        override fun line(x1: Float, y1: Float, x2: Float, y2: Float, width: Float, color: Int) {}
        override fun glassRect(rect: UiRect, radius: Float, tint: Int) {}
        override fun image(image: UiImage, rect: UiRect, tint: Int) {}
        override fun image(image: UiImage, rect: UiRect, tint: Int, source: UiRect, cornerRadius: Float) {}
        override fun text(text: String, x: Float, y: Float, style: UiTextStyle, color: Int) {}
    }
    private fun scene() = UiScene(UiTextMeasurer { text, _ -> text.length * 8f }).also { it.setContent { Text("host") } }
    private class Recorder : UiHostFrameObserver {
        val events = mutableListOf<String>()
        override fun beginFrame(scene: UiScene): UiHostFrameObservation {
            events.add("begin")
            return object : UiHostFrameObservation {
                override fun onPrepareStart() { events.add("prepareStart") }
                override fun onPrepareEnd() { events.add("prepareEnd") }
                override fun onDrawStart() { events.add("drawStart") }
                override fun onDrawEnd() { events.add("drawEnd") }
                override fun onFrameFinished() { events.add("finished") }
                override fun close() { events.add("close") }
            }
        }
        override fun onDetached(scene: UiScene) { events.add("detached") }
    }

    @Test fun noObserverAndNestedNullableBlocksRunOnceAndOnlyOuterPhasesAreObserved() {
        val scene = scene(); val canvas = Canvas(); var operations = 0
        try {
            assertNull(scene.withHostFrame { operations++; null })
            assertEquals(1, operations)
            val observer = Recorder(); val handle = scene.observeHostFrames(observer)
            assertNull(scene.withHostFrame {
                operations++
                scene.withHostFrame { operations++; scene.prepare(120f, 80f); scene.draw(canvas); null }
            })
            assertEquals(3, operations)
            assertEquals(listOf("begin", "prepareStart", "prepareEnd", "drawStart", "drawEnd", "finished", "close"), observer.events)
            assertEquals(1L, scene.compositionCount); assertEquals(1L, scene.layoutCount); assertEquals(1L, scene.drawCount)
            observer.events.clear()
            scene.invalidate()
            scene.withHostFrame { scene.draw(canvas) }
            // draw's internal prepareInput belongs to the outer draw CPU interval.
            assertEquals(listOf("begin", "drawStart", "drawEnd", "finished", "close"), observer.events)
            handle.close(); handle.close()
            assertEquals("detached", observer.events.last())
            observer.events.clear()
            assertNull(scene.withHostFrame { operations++; null })
            assertEquals(4, operations); assertTrue(observer.events.isEmpty())
        } finally { scene.close() }
    }

    @Test fun observerFailuresDoNotRepeatWorkOrMaskTheOriginalHostOrDrawException() {
        val scene = scene(); val canvas = Canvas(); val good = Recorder()
        val callbackFailure = IllegalStateException("observer prepare")
        val closeFailure = IllegalArgumentException("observer close")
        val beginFailure = IllegalStateException("observer begin")
        val detachFailure = IllegalStateException("observer detach")
        val failures = mutableListOf<Throwable>(); var badBegins = 0; var detached = 0; var operations = 0
        try {
            scene.observeHostFrames(good)
            scene.observeHostFrames(object : UiHostFrameObserver {
                override fun beginFrame(scene: UiScene): UiHostFrameObservation {
                    badBegins++
                    return object : UiHostFrameObservation {
                        override fun onPrepareStart() { throw callbackFailure }
                        override fun close() { throw closeFailure }
                    }
                }
                override fun onDetached(scene: UiScene) { detached++; throw detachFailure }
            }, onFailure = { failures.add(it); throw IllegalStateException("failure reporter") })
            scene.observeHostFrames(UiHostFrameObserver { throw beginFailure }, onFailure = failures::add)
            val hostFailure = IllegalStateException("presentation failed")
            assertSame(hostFailure, assertFailsWith<IllegalStateException> {
                scene.withHostFrame { operations++; scene.prepare(120f, 80f); throw hostFailure }
            })
            assertEquals(1, operations); assertEquals(1, badBegins); assertEquals(1, detached)
            assertTrue(failures.any { it === callbackFailure }); assertTrue(failures.any { it === closeFailure }); assertTrue(failures.any { it === beginFailure }); assertTrue(failures.any { it === detachFailure })
            assertEquals(listOf("begin", "prepareStart", "prepareEnd", "close"), good.events)
            good.events.clear()
            val drawFailure = IllegalArgumentException("canvas failed"); canvas.failure = drawFailure
            assertSame(drawFailure, assertFailsWith<IllegalArgumentException> { scene.withHostFrame { operations++; scene.draw(canvas) } })
            assertEquals(2, operations)
            assertEquals(listOf("begin", "drawStart", "drawEnd", "close"), good.events)
            canvas.failure = null; good.events.clear()
            assertEquals("idle", scene.withHostFrame { "idle" })
            assertEquals(listOf("begin", "finished", "close"), good.events)
            assertEquals(1, badBegins)
        } finally { scene.close() }
    }

    @Test fun detachAndReaddTheSameObserverPreserveExactRegistrationIdentity() {
        val scene = scene(); var begins = 0; var closes = 0; var detached = 0; var finishes = 0
        val failure = IllegalStateException("old callback")
        val errors = mutableListOf<Throwable>()
        lateinit var handle: AutoCloseable
        lateinit var replacement: AutoCloseable
        var replace = true
        lateinit var observer: UiHostFrameObserver
        observer = object : UiHostFrameObserver {
            override fun beginFrame(scene: UiScene): UiHostFrameObservation {
                begins++
                return object : UiHostFrameObservation {
                    override fun onPrepareStart() {
                        if (replace) {
                            replace = false; handle.close()
                            replacement = scene.observeHostFrames(observer, onFailure = errors::add)
                            throw failure
                        }
                    }
                    override fun onFrameFinished() { finishes++ }
                    override fun close() { closes++ }
                }
            }
            override fun onDetached(scene: UiScene) { detached++ }
        }
        try {
            handle = scene.observeHostFrames(observer, onFailure = errors::add)
            scene.withHostFrame { scene.prepare(120f, 80f) }
            assertEquals(1, begins); assertEquals(1, closes); assertEquals(1, detached); assertEquals(0, finishes)
            assertSame(failure, errors.single())
            handle.close()
            scene.withHostFrame { scene.prepare(120f, 80f) }
            assertEquals(2, begins); assertEquals(2, closes); assertEquals(1, finishes)
            scene.withHostFrame { scene.close() }
            assertEquals(3, begins); assertEquals(3, closes); assertEquals(2, detached); assertEquals(1, finishes)
            replacement.close()
            assertEquals(2, detached)
        } finally { scene.close() }
    }

    @Test fun subscriptionChangesDuringBeginAndIdleSceneCloseRespectTheBound() {
        val scene = scene(); val victim = Recorder(); val added = Recorder()
        lateinit var victimHandle: AutoCloseable
        var addedHandle: AutoCloseable? = null
        val controller = scene.observeHostFrames(UiHostFrameObserver {
            victimHandle.close()
            if (addedHandle == null) addedHandle = scene.observeHostFrames(added)
            object : UiHostFrameObservation { override fun close() {} }
        })
        victimHandle = scene.observeHostFrames(victim)
        try {
            scene.withHostFrame {}
            assertEquals(listOf("detached"), victim.events)
            assertTrue(added.events.isEmpty())
            scene.withHostFrame {}
            assertEquals(listOf("begin", "finished", "close"), added.events)
            controller.close(); addedHandle?.close()
            val shared = Recorder()
            val first = scene.observeHostFrames(shared); val second = scene.observeHostFrames(shared)
            first.close(); first.close(); second.close()
            assertEquals(listOf("detached", "detached"), shared.events, "Detach is per registration, not observer instance")
            val observers = List(16) { Recorder() }
            val handles = observers.map { scene.observeHostFrames(it) }
            assertFailsWith<IllegalStateException> { scene.observeHostFrames(Recorder()) }
            scene.close()
            for (observer in observers) assertEquals(listOf("detached"), observer.events)
            handles.forEach { it.close() }
            for (observer in observers) assertEquals(listOf("detached"), observer.events)
        } finally { scene.close() }
    }
}
