@file:OptIn(com.mcal.ui.InternalUiApi::class)

package com.mcal.ui

import com.mcal.lifecycle.Lifecycle
import com.mcal.lifecycle.LifecycleState
import com.mcal.ui.geometry.UiRect
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.runtime.Composable
import com.mcal.ui.unit.dp
import com.mcal.ui.runtime.UiCompositionOwner
import com.mcal.ui.runtime.UiScene
import com.mcal.ui.runtime.mutableStateOf
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

@Composable
private fun ExtractedNativeSurface(surface: NativeSurface) { NativeSurface(surface, Modifier.size(50.dp)) }

@OptIn(ExperimentalCoroutinesApi::class)
class NativeSurfaceOwnershipTest {
    private class Surface(val finished: CompletableDeferred<Unit> = CompletableDeferred(Unit)) : NativeSurface {
        var closed = 0
        var finalizing = false
        var finalized = false
        var detached = false
        var callback: ((Boolean) -> Unit)? = null
        var clip = UiRect(0f, 0f, 0f, 0f)
        var visible = false
        override fun place(bounds: UiRect, clip: UiRect, visible: Boolean, focused: Boolean) {
            this.clip = clip; this.visible = visible
        }
        override fun observeFocus(callback: (Boolean) -> Unit): AutoCloseable {
            this.callback = callback
            return AutoCloseable { detached = true }
        }
        override fun close() { if (closed == 0) closed++ }
        override suspend fun closeAndJoin() { close(); finalizing = true; finished.await(); finalized = true }
    }

    private fun TestScope.scene() = UiScene(UiTextMeasurer { text, _ -> text.length * 8f }).apply {
        attachOwner(UiCompositionOwner(Lifecycle(LifecycleState.Started), StandardTestDispatcher(testScheduler)))
    }

    @Test fun ordinarySurfaceCallsKeepIndependentOwnershipAndJoinRemovedNativeResources() = runTest {
        val scene = scene(); val shown = mutableStateOf(true)
        val finished = CompletableDeferred<Unit>(); val first = Surface(finished); val second = Surface()
        try {
            scene.setComposableContent {
                if (shown.value) ExtractedNativeSurface(first)
                ExtractedNativeSurface(second)
            }
            scene.prepare(120f, 140f)
            assertTrue(first.visible); assertTrue(second.visible)
            assertTrue(scene.nativeSurfaceAt(first.clip.x + 1f, first.clip.y + 1f))
            assertTrue(scene.nativeSurfaceAt(second.clip.x + 1f, second.clip.y + 1f))
            shown.value = false; scene.prepare(120f, 140f); runCurrent()
            assertTrue(first.detached); assertEquals(1, first.closed); assertTrue(first.finalizing)
            assertEquals(0, second.closed); assertTrue(second.visible)
            val closing = async { scene.closeAndJoin() }; runCurrent()
            assertFalse(closing.isCompleted)
            assertTrue(second.finalized)
            finished.complete(Unit); runCurrent(); closing.await()
            assertTrue(first.finalized); assertEquals(1, second.closed)
        } finally { finished.complete(Unit); scene.closeAndJoin() }
    }

    @Test fun runtimeResourceOwnerAcceptsAndJoinsUiSurfaces() = runTest {
        val released = CompletableDeferred<Unit>()
        val surface = Surface(released)
        val owner = com.mcal.runtime.ResourceOwner()
        owner.own(surface)
        val closing = async { owner.closeAndJoin() }
        runCurrent()
        assertEquals(1, surface.closed)
        assertFalse(closing.isCompleted)
        released.complete(Unit); closing.await()
        assertTrue(surface.finalized)
        owner.closeAndJoin()
        assertEquals(1, surface.closed)
    }

    @Test fun removingAViewStartsFinalizationImmediatelyAndCloseAwaitsItsCompletion() = runTest {
        val scene = scene()
        val shown = mutableStateOf(true)
        val finished = CompletableDeferred<Unit>()
        val surface = Surface(finished)
        scene.setContent { if (shown.value) NativeSurface("web", Modifier.width(120f).height(80f), surface) }
        scene.prepare(100f, 100f)
        assertTrue(surface.visible)
        assertEquals(100f, surface.clip.width)
        assertTrue(scene.nativeSurfaceAt(90f, 40f))
        shown.value = false; scene.prepare(100f, 100f)
        assertEquals(1, surface.closed)
        assertTrue(surface.detached)
        surface.callback?.invoke(true)
        assertFalse(scene.nativeSurfaceFocused)
        runCurrent()
        assertTrue(surface.finalizing)
        val closing = async { scene.closeAndJoin() }
        runCurrent(); assertFalse(closing.isCompleted)
        finished.complete(Unit); closing.await()
        assertTrue(surface.finalized)
    }

    @Test fun completedFinalizersDoNotExhaustTheBoundedRetirementRegistry() = runTest {
        val scene = scene()
        var current: Surface? = null
        scene.setContent { current?.let { NativeSurface("web", Modifier.width(50f).height(50f), it) } }
        repeat(300) {
            val surface = Surface(); current = surface
            scene.invalidate(); scene.prepare(100f, 100f)
            current = null; scene.invalidate(); scene.prepare(100f, 100f)
            runCurrent()
            assertTrue(surface.finalized)
        }
        scene.closeAndJoin()
    }

    @Test fun aCancelledCallerStillAwaitsNativeRelease() = runTest {
        val scene = scene(); val finished = CompletableDeferred<Unit>()
        scene.setContent { NativeSurface("web", Modifier.width(50f).height(50f), Surface(finished)) }
        scene.prepare(100f, 100f)
        val closing = launch { scene.closeAndJoin() }
        runCurrent(); closing.cancel(); runCurrent()
        assertFalse(closing.isCompleted)
        finished.complete(Unit); closing.join()
        assertTrue(closing.isCompleted)
    }
}
