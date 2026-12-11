@file:OptIn(com.mcal.ui.InternalUiApi::class)

package com.mcal.devtools

import com.mcal.lifecycle.Lifecycle
import com.mcal.lifecycle.LifecycleState
import com.mcal.savedstate.SavedStateRegistry
import com.mcal.ui.InternalUiApi
import com.mcal.ui.runtime.Composable
import com.mcal.ui.input.UiInputMode
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.render.UiCanvas
import com.mcal.ui.runtime.UiCompositionOwner
import com.mcal.ui.runtime.UiScene
import com.mcal.ui.semantics.UiAccessibilityRequest
import com.mcal.ui.semantics.UiSemantics
import com.mcal.ui.input.UiKey
import kotlinx.coroutines.*

public enum class IdleResult { Idle, AnimationActive, FrameLimitReached }

/**
 * Owns an SDK scene, lifecycle and saved-state registry. All methods run on the supplied UI
 * dispatcher; callers must keep it pumping through closeAndJoin. The deterministic default text
 * measurer is approximate; pass an SDK text-engine measurer for production font geometry.
 */
public class PreviewHarness private constructor(
    @InternalUiApi public val scene: UiScene, public val lifecycle: Lifecycle, public val canvas: RecordingCanvas,
    private val owner: UiCompositionOwner, public val approximateTextMetrics: Boolean,
    width: Float, height: Float,
) {
    public var width: Float = width; private set
    public var height: Float = height; private set
    public var elapsedNanos: Long = 0; private set
    private var closed = false
    private var closing: CompletableDeferred<Unit>? = null
    public fun resize(width: Float, height: Float) {
        require(width.isFinite() && height.isFinite() && width >= 0f && height >= 0f)
        check(!closed); this.width = width; this.height = height
    }
    public fun saveState(): String {
        check(!closed)
        return checkNotNull(owner.savedStateRegistry).encode()
    }
    public fun moveLifecycle(state: LifecycleState) { check(!closed); lifecycle.moveTo(state) }
    public fun frame(nanos: Long = 16_666_667, target: UiCanvas = canvas) {
        check(!closed); require(nanos in 0..1_000_000_000)
        check(elapsedNanos <= Long.MAX_VALUE - nanos); elapsedNanos += nanos
        if (target === canvas) canvas.clear()
        scene.prepare(width, height); scene.draw(target, nanos.toFloat() / 1_000_000_000f)
    }
    /** A bounded wait distinguishes continuous animation from an ordinary dirty-frame loop. */
    public suspend fun awaitIdle(maximumFrames: Int = 120, frameNanos: Long = 16_666_667): IdleResult {
        require(maximumFrames in 1..100_000 && frameNanos in 0..1_000_000_000)
        check(!closed)
        repeat(maximumFrames) {
            currentCoroutineContext().ensureActive(); yield()
            if (!scene.needsDraw && !scene.needsAnimationFrame) return IdleResult.Idle
            frame(frameNanos)
        }
        return if (scene.animationActive) IdleResult.AnimationActive else IdleResult.FrameLimitReached
    }
    public suspend fun awaitCondition(maximumFrames: Int = 120, frameNanos: Long = 16_666_667, predicate: () -> Boolean): Boolean {
        require(maximumFrames in 1..100_000 && frameNanos in 0..1_000_000_000)
        check(!closed)
        repeat(maximumFrames) {
            currentCoroutineContext().ensureActive(); yield()
            if (predicate()) return true
            frame(frameNanos)
        }
        return predicate()
    }
    public fun semantics(): List<UiSemantics> { check(!closed); scene.prepare(width, height); return scene.semantics() }
    public fun action(request: UiAccessibilityRequest): Boolean { check(!closed); scene.prepare(width, height); return scene.performAccessibilityAction(request) }
    public fun click(key: String): Boolean {
        check(!closed); scene.prepare(width, height)
        val bounds = scene.semantics().firstOrNull { it.key == key }?.bounds ?: return false
        if (bounds.width <= 0f || bounds.height <= 0f) return false
        val x = bounds.x + bounds.width / 2; val y = bounds.y + bounds.height / 2
        val down = scene.pointerDown(1, x, y, UiInputMode.Touch)
        if (!down) return false
        return try { scene.pointerUp(1, x, y) } catch (error: Throwable) { scene.cancelPointer(); throw error }
    }
    public fun drag(fromX: Float, fromY: Float, toX: Float, toY: Float, steps: Int = 8): Boolean {
        check(!closed); require(steps in 1..1024 && listOf(fromX, fromY, toX, toY).all { it.isFinite() })
        scene.prepare(width, height)
        if (!scene.pointerDown(1, fromX, fromY, UiInputMode.Touch)) return false
        return try {
            for (step in 1..steps) {
                val fraction = step.toFloat() / steps
                scene.pointerMove(1, fromX + (toX - fromX) * fraction, fromY + (toY - fromY) * fraction)
            }
            scene.pointerUp(1, toX, toY)
        } catch (error: Throwable) { scene.cancelPointer(); throw error }
    }
    public fun scroll(x: Float, y: Float, delta: Float): Boolean { check(!closed); scene.prepare(width, height); return scene.wheel(x, y, delta) }
    public fun key(key: UiKey): Boolean { check(!closed); return scene.key(key) }
    public fun type(text: String): Boolean { check(!closed); return scene.typeText(text) }
    public suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
        val existing = closing
        if (existing != null) existing.await()
        else {
            val completion = CompletableDeferred<Unit>(); closing = completion
            closed = true
            var failure: Throwable? = null
            try { lifecycle.moveTo(LifecycleState.Destroyed) } catch (e: Throwable) { failure = e }
            try { scene.closeAndJoin() } catch (e: Throwable) { if (failure == null) failure = e else failure.addSuppressed(e) }
            try { owner.closeAndJoin() } catch (e: Throwable) { if (failure == null) failure = e else failure.addSuppressed(e) }
            if (failure == null) completion.complete(Unit) else completion.completeExceptionally(failure)
            completion.await()
        }
        Unit
    }
    public companion object {
        /** Previews ordinary composable content through the same scene entry as SDK windows. */
        public suspend fun create(parent: CoroutineScope, width: Float, height: Float, measurer: UiTextMeasurer? = null,
            content: @Composable () -> Unit): PreviewHarness =
            createConfigured(parent, width, height, measurer, SavedStateRegistry()) { it.setComposableContent(content) }

        public suspend fun createRestored(
            parent: CoroutineScope,
            width: Float,
            height: Float,
            savedState: String,
            measurer: UiTextMeasurer? = null,
            content: @Composable () -> Unit,
        ): PreviewHarness =
            createConfigured(parent, width, height, measurer, SavedStateRegistry.decode(savedState)) {
                it.setComposableContent(content)
            }

        private suspend fun createConfigured(parent: CoroutineScope, width: Float, height: Float, measurer: UiTextMeasurer?,
            registry: SavedStateRegistry, installContent: (UiScene) -> Unit): PreviewHarness {
            require(parent.coroutineContext[Job] != null)
            require(width.isFinite() && height.isFinite() && width >= 0f && height >= 0f)
            val lifecycle = Lifecycle()
            val owner = UiCompositionOwner(lifecycle, parent.coroutineContext, registry)
            val scene = UiScene(measurer ?: UiTextMeasurer { text, style -> text.length * style.size * .5f })
            try {
                scene.attachOwner(owner); installContent(scene)
                lifecycle.moveTo(LifecycleState.Created); lifecycle.moveTo(LifecycleState.Started); lifecycle.moveTo(LifecycleState.Resumed)
                currentCoroutineContext().ensureActive()
                return PreviewHarness(scene, lifecycle, RecordingCanvas(), owner, measurer == null, width, height)
            } catch (error: Throwable) {
                withContext(NonCancellable) {
                    try { scene.closeAndJoin() } catch (close: Throwable) { error.addSuppressed(close) }
                    try { owner.closeAndJoin() } catch (close: Throwable) { error.addSuppressed(close) }
                }
                throw error
            }
        }
    }
}
