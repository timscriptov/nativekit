@file:OptIn(com.mcal.ui.InternalUiApi::class)

package com.mcal.ui.runtime

import com.mcal.ui.UiScope
import com.mcal.runtime.AsyncCloseable
import com.mcal.ui.animation.UiSpring
import com.mcal.ui.focus.FocusDirection
import com.mcal.ui.geometry.UiInsets
import com.mcal.ui.geometry.UiRect
import com.mcal.ui.input.UiInputMode
import com.mcal.ui.input.UiInteractionState
import com.mcal.ui.input.UiKey
import com.mcal.ui.input.UiTextAction
import com.mcal.ui.input.UiTextInput
import com.mcal.ui.layout.UiLayout
import com.mcal.ui.Modifier
import com.mcal.ui.layout.UiPlacement
import com.mcal.ui.lazy.LazyListScope
import com.mcal.ui.lazy.LazyListState
import com.mcal.ui.lazy.UiLazyRuntime
import com.mcal.ui.render.UiCanvas
import com.mcal.ui.render.UiTextCache
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.semantics.UiSemantics
import com.mcal.ui.semantics.UiSemanticsRange
import com.mcal.ui.semantics.UiAccessibilityAction
import com.mcal.ui.semantics.UiAccessibilityRequest
import com.mcal.ui.text.TextRange
import com.mcal.ui.theme.UiColors
import com.mcal.ui.theme.UiTextStyle
import com.mcal.ui.theme.UiTheme
import com.mcal.ui.widget.UiButtonStyle
import com.mcal.ui.widget.UiNode
import com.mcal.lifecycle.LifecycleObservation
import com.mcal.lifecycle.LifecycleState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/**
 * Single-owner retained runtime. No per-frame composition, layout, text measurement, or GPU calls.
 */
@com.mcal.ui.InternalUiApi
public class UiScene(measurer: UiTextMeasurer, private val textInput: UiTextInput? = null) : AutoCloseable, AsyncCloseable {
    private class NativeEntry(val surface: com.mcal.ui.NativeSurface, var observation: AutoCloseable? = null)
    private val nativeSurfaces = LinkedHashMap<String, NativeEntry>()
    private val nativeFinalizers = LinkedHashSet<kotlinx.coroutines.Job>()
    private var nativeCleanupJob: kotlinx.coroutines.CompletableJob? = null
    private var nativeCleanupScope: kotlinx.coroutines.CoroutineScope? = null
    private var nativeCleanupFailure: Throwable? = null
    private var nativeCleanupFailureCount = 0
    private var placingNativeSurfaces = false

    internal fun attachNativeSurface(key: String, surface: com.mcal.ui.NativeSurface): AutoCloseable {
        check(!closed && key !in nativeSurfaces)
        check(nativeSurfaces.size + nativeFinalizers.size < 256) { "Too many active or closing native surfaces" }
        if (nativeCleanupScope == null) {
            val context = checkNotNull(owner) { "NativeSurface requires a UiCompositionOwner" }.cleanupContext
            nativeCleanupJob = kotlinx.coroutines.SupervisorJob()
            nativeCleanupScope = kotlinx.coroutines.CoroutineScope(context + nativeCleanupJob!!)
        }
        val entry = NativeEntry(surface)
        nativeSurfaces[key] = entry
        try {
            entry.observation = surface.observeFocus { focused ->
                if (!closed && nativeSurfaces[key] === entry && !placingNativeSurfaces) {
                    if (focused && inputFlat.any { it.node.key == key }) setFocus(key, false)
                    else if (!focused && focusedKey == key) setFocus(null, false)
                }
            }
            updateNativeSurfaces()
        } catch (error: Throwable) {
            nativeSurfaces.remove(key)
            try { entry.observation?.close() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
            try { surface.close() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
            finalizeNativeSurface(surface)
            throw error
        }
        return AutoCloseable {
            if (nativeSurfaces[key] === entry) {
                nativeSurfaces.remove(key)
                try { entry.observation?.close() } finally {
                    entry.observation = null
                    try { surface.close() } finally { finalizeNativeSurface(surface) }
                }
            }
        }
    }

    /** Start finalization on the host dispatcher immediately, retaining only unfinished jobs. */
    private fun finalizeNativeSurface(surface: com.mcal.ui.NativeSurface) {
        lateinit var job: kotlinx.coroutines.Job
        job = requireNotNull(nativeCleanupScope).launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try { surface.closeAndJoin() } catch (error: Throwable) {
                val previous = nativeCleanupFailure
                if (previous == null) nativeCleanupFailure = error
                else if (previous !== error && nativeCleanupFailureCount < 8) previous.addSuppressed(error)
                nativeCleanupFailureCount++
            } finally { nativeFinalizers.remove(job) }
        }
        nativeFinalizers.add(job)
        job.start()
    }

    private fun updateNativeSurfaces() {
        if (placingNativeSurfaces) return
        placingNativeSurfaces = true
        try {
            for ((key, entry) in nativeSurfaces.toMap()) {
                val placement = flat.firstOrNull { it.node.key == key }
                val bounds = placement?.bounds ?: UiRect(0f, 0f, 0f, 0f)
                val clip = placement?.clip?.intersect(viewport)?.intersect(bounds) ?: bounds
                val visible = !closed && placement != null && clip.width > 0f && clip.height > 0f &&
                    inputFlat.any { it.node.key == key }
                entry.surface.place(bounds, clip, visible, visible && focusedKey == key)
            }
        } finally { placingNativeSurfaces = false }
    }

    /** Platform routing uses this before scene pointer/scroll translation. */
    public fun nativeSurfaceAt(x: Float, y: Float): Boolean = inputFlat.any {
        it.node.key in nativeSurfaces && it.bounds.intersect(it.clip).intersect(viewport).contains(x, y)
    }
    public val nativeSurfaceFocused: Boolean get() = focusedKey in nativeSurfaces

    private var closed = false
    private var diagnostics: UiDiagnosticState? = null
    private var hostFrames: UiHostFrameState? = null
    private var hostFrameDepth = 0

    /**
     * Passive CPU frame observations on this scene's owning UI thread; at most 16 registrations.
     * Detach closes the in-flight observation and calls onDetached once per registration, even
     * when the same observer instance is registered more than once. Notification errors remove
     * only that registration and are reported safely through onFailure.
     */
    public fun observeHostFrames(observer: UiHostFrameObserver, onFailure: (Throwable) -> Unit = {}): AutoCloseable {
        check(!closed) { "Scene is closed" }
        val state = hostFrames ?: UiHostFrameState().also { hostFrames = it }
        return state.subscribe(this, observer, onFailure)
    }

    /**
     * Wrap existing host prepare/accessibility/draw/present work without repeating it. With no
     * observers this invokes block directly without allocating frame state. Nested calls on this
     * scene join the outer frame: each block runs once, with only one observer begin/finish cycle.
     * Only outermost prepare/draw calls are timed; draw's internal preparation belongs to draw.
     */
    public fun <T> withHostFrame(block: () -> T): T {
        check(!closed) { "Scene is closed" }
        if (hostFrameDepth != 0) return block()
        hostFrameDepth++
        val frames = hostFrames
        try { return if (frames == null) block() else frames.frame(this, block) }
        finally { hostFrameDepth-- }
    }

    /** Opt in on the UI dispatcher. Call [drainDiagnostics] between scene operations. */
    public fun observeDiagnostics(observer: (UiDiagnosticEvent) -> Unit): AutoCloseable {
        check(!closed) { "Scene is closed" }
        val state = diagnostics ?: UiDiagnosticState().also { diagnostics = it }
        return state.subscribe(observer)
    }
    public fun drainDiagnostics(): Int { check(!composing) { "Drain diagnostics outside composition" }; return diagnostics?.drain() ?: 0 }
    public val droppedDiagnosticEvents: Long get() = diagnostics?.dropped ?: 0
    /** Traverses current placements only when explicitly requested; contains no text or callbacks. */
    public fun diagnosticTree(maximumNodes: Int = 4096): UiDiagnosticTree {
        require(maximumNodes in 1..16_384)
        val output = ArrayList<UiDiagnosticNode>()
        val stack = ArrayDeque<Pair<UiPlacement, String?>>()
        placed?.let { stack.addLast(it to null) }
        var truncated = false
        while (stack.isNotEmpty() && output.size < maximumNodes) {
            val (item, parent) = stack.removeLast(); val node = item.node
            if (node.key.length > 1024) { truncated = true; continue }
            val type = when (node) {
                is UiNode.Dialog -> "Dialog"; is UiNode.LazyList -> "LazyList"; is UiNode.Refresh -> "Refresh"
                is UiNode.TabStrip -> "TabStrip"; is UiNode.Group -> "Group"; is UiNode.Text -> "Text"
                is UiNode.Button -> "Button"; is UiNode.Toggle -> "Toggle"; is UiNode.Slider -> "Slider"
                is UiNode.TextField -> "TextField"; is UiNode.Progress -> "Progress"; is UiNode.Space -> "Space"
                is UiNode.Divider -> "Divider"; is UiNode.Icon -> "Icon"; is UiNode.Choice -> "Choice"
                is UiNode.Image -> "Image"; is UiNode.CircularProgress -> "CircularProgress"
                is UiNode.Skeleton -> "Skeleton"; is UiNode.Drawing -> "Drawing"
                else -> "Other"
            }
            output.add(UiDiagnosticNode(node.key, type, parent, item.bounds, item.clip))
            for (index in item.children.indices.reversed()) {
                if (stack.size + output.size >= maximumNodes) { truncated = true; break }
                stack.addLast(item.children[index] to node.key)
            }
        }
        if (stack.isNotEmpty()) truncated = true
        return UiDiagnosticTree(output, truncated, dirty || recomposeGroups.values.any { it.dirty }, layoutDirty, drawDirty)
    }
    private var owner: UiCompositionOwner? = null
    private var lifecycleObservation: LifecycleObservation? = null
    private var savedStateRegistration: AutoCloseable? = null
    private val restoredSaveable = LinkedHashMap<String, JsonElement>()
    private val saveableProviders = LinkedHashMap<String, () -> JsonElement>()
    private class Effect(val keys: List<Any?>, val resource: AutoCloseable)
    private class PendingEffect(val keys: List<Any?>, val start: () -> AutoCloseable)
    private val effects = LinkedHashMap<String, Effect>()
    private val pendingEffects = LinkedHashMap<String, PendingEffect>()
    private val usedEffects = HashSet<String>()

    /** Attach before the first composition. This scene owns the owner's effect scope. */
    public fun attachOwner(value: UiCompositionOwner) {
        check(!closed && owner == null && compositionCount == 0L) { "Attach one owner before composing" }
        value.attach(::close)
        owner = value
        value.savedStateRegistry?.let { registry ->
            val restored = registry.consume(value.savedStateKey)?.jsonObject
            restored?.get("state")?.jsonObject?.let { restoredSaveable.putAll(it) }
            restored?.get("scroll")?.jsonObject?.forEach { (key, offset) ->
                val number = offset.jsonPrimitive.float
                if (number.isFinite() && number >= 0f) scroll[key] = number
            }
            pendingFocus = restored?.get("focus")?.jsonPrimitive?.contentOrNull
            savedStateRegistration = registry.register(value.savedStateKey) { saveState() }
        }
        val observation = value.lifecycle.observe { if (it == LifecycleState.Destroyed) close() }
        if (closed) observation.close() else lifecycleObservation = observation
    }

    private fun saveState(): JsonElement = buildJsonObject {
        put("state", JsonObject(restoredSaveable.toMutableMap().apply {
            saveableProviders.forEach { (key, provider) -> put(key, provider()) }
        }))
        put("scroll", JsonObject(scroll.mapValues { JsonPrimitive(it.value) }))
        (focusedKey ?: pendingFocus)?.let { put("focus", JsonPrimitive(it)) }
    }

    /** Composition, layout and drawing are independently invalidated on the host UI thread. */
    public val needsDraw: Boolean get() = !closed && (drawDirty || dirty || layoutDirty || recomposeGroups.values.any { it.dirty })
    public fun invalidateLayout() { if (!closed) { layoutDirty = true; drawDirty = true; diagnostics?.record(UiDiagnosticReason.Layout) } }
    public fun invalidateDraw() { if (!closed) { drawDirty = true; diagnostics?.record(UiDiagnosticReason.Draw) } }

    internal fun effect(key: String, keys: List<Any?>, start: () -> AutoCloseable) {
        check(!closed && composing) { "Effects must be declared during composition" }
        require(usedEffects.add(key)) { "Duplicate effect key: $key" }
        recordInGroups { it.effects.add(key) }
        pendingEffects[key] = PendingEffect(keys, start)
    }

    internal fun launchedEffect(key: String, keys: List<Any?>, minimum: LifecycleState, block: suspend CoroutineScope.() -> Unit) {
        val effectOwner = checkNotNull(owner) { "LaunchedEffect requires a UiCompositionOwner" }
        effect(key, keys + minimum) { effectOwner.launchEffect(key, minimum, block) }
    }

    private fun commitEffects() {
        var failure: Throwable? = null
        effects.keys.filter { it !in usedEffects || pendingEffects[it]?.keys?.let { keys -> keys != effects[it]?.keys } == true }
            .forEach { key ->
                val resource = effects.remove(key)?.resource
                try { resource?.close() } catch (error: Throwable) {
                    if (failure == null) failure = error else if (failure !== error) failure?.addSuppressed(error)
                }
            }
        failure?.let { throw it }
        pendingEffects.toList().forEach { (key, pending) ->
            if (!closed && key in usedEffects && key !in effects) {
                val resource = pending.start()
                if (closed) resource.close() else effects[key] = Effect(pending.keys, resource)
            }
        }
        pendingEffects.clear()
    }

    internal fun rememberListState(key: String, initial: () -> LazyListState): LazyListState =
        if (owner?.savedStateRegistry != null) rememberSaveable(key, com.mcal.ui.lazy.LazyListStateSaver, initial).value
        else remember(key, initial).value

    internal fun <T> rememberSaveable(key: String, saver: UiSaver<T>, initial: () -> T): UiState<T> {
        check(owner?.savedStateRegistry != null) { "rememberSaveable requires an owner's saved-state registry" }
        val state = remember(key) {
            val encoded = restoredSaveable[key]
            if (encoded != null) saver.restore(encoded) else initial()
        }
        restoredSaveable.remove(key)
        saveableProviders[key] = { saver.save(state.value) }
        return state
    }

    /** Detaches callbacks synchronously and cancels all composition-owned work. */
    override fun close() {
        if (closed) return
        closed = true
        hostFrames?.close(); hostFrames = null
        diagnostics?.close(); diagnostics = null
        var failure: Throwable? = null
        fun release(block: () -> Unit) {
            try { block() } catch (error: Throwable) {
                if (failure == null) failure = error else if (failure !== error) failure?.addSuppressed(error)
            }
        }
        release { lifecycleObservation?.close() }; lifecycleObservation = null
        release { savedStateRegistration?.close() }; savedStateRegistration = null
        release { owner?.close() }
        release { cancelPointer() }
        release { setFocus(null, false) }
        release { textFields.update(emptyList(), null, theme, rightToLeft, viewport) }
        compositionReads.close()
        drawingReads.close()
        recomposeGroups.values.forEach { it.reads.close() }
        recomposeGroups.clear()
        effects.values.toList().forEach { release { it.resource.close() } }
        effects.clear(); pendingEffects.clear(); usedEffects.clear()
        nativeCleanupJob?.complete()
        lazyLists.values.forEach { runtime -> runtime.state.invalidate = {}; release { runtime.pager?.detach() } }
        lazyLists.clear()
        remembered.values.forEach { it.bindInvalidation {} }
        remembered.clear(); saveableProviders.clear(); restoredSaveable.clear()
        snapshotReads.clear(); overlays.clear(); contentNodes = emptyList(); flat.clear(); inputFlat = emptyList(); placed = null
        root = UiNode.Group("@root", Modifier, UiNode.Axis.Overlay, 0f, emptyList())
        scroll.clear(); springs.clear(); anchorReads.clear(); usedRemembered.clear(); usedLazyLists.clear(); usedRecomposeGroups.clear()
        measurer.clear(); tooltipPresenter.clear()
        content = {}; onActivation = {}; onTextFieldFocus = {}; emojiImages = { null }
        dirty = false; layoutDirty = false; drawDirty = false
        failure?.let { throw it }
    }

    override suspend fun closeAndJoin() {
        try { close() } finally {
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    nativeCleanupJob?.join()
                    nativeCleanupFailure?.let { throw it }
                }
            } finally { owner?.closeAndJoin() }
        }
    }

    private val emojiText=com.mcal.ui.render.UiEmojiText(measurer)
    private val measurer = UiTextCache(emojiText)
    public var emojiImages:(com.mcal.emoji.Emoji)->com.mcal.ui.widget.UiImage?={null}
        set(value) {
            field=value
            emojiText.images=value
            if(!composing)invalidateFontMetrics() else layoutDirty=true
        }
    public var onTextFieldFocus:(String?)->Unit={}

    private val tooltipPresenter = UiTooltipPresenter(this.measurer)
    public var onActivation: (String) -> Unit = {}
    public var theme: UiTheme = UiTheme()
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    public var rightToLeft: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                layoutDirty = true
            }
        }

    public var focusedKey: String? = null
        private set

    public var inputMode: UiInputMode = UiInputMode.Touch
        private set
    private var keyboardPressedKey: String? = null
    public val focusVisible: Boolean get() = inputMode == UiInputMode.Keyboard || inputMode == UiInputMode.Gamepad
    public fun useInputMode(mode: UiInputMode) {
        if (mode == inputMode) return
        inputMode = mode
        hoverKey = null
        keyboardPressedKey = null
        invalidate()
    }
    public fun releaseKey() { if(keyboardPressedKey!=null){keyboardPressedKey = null;invalidate()} }
    public fun interactionState(key: String): UiInteractionState {
        val node = flat.firstOrNull { it.node.key == key }?.node
        val focused = focusedKey == key
        return UiInteractionState(
            hovered = inputMode == UiInputMode.Pointer && hoverKey == key,
            focused = focused,
            pressed = capturedKey == key && !dragging || keyboardPressedKey == key,
            selected = when (node) { is UiNode.Button -> node.selected == true; is UiNode.Toggle -> node.checked; is UiNode.Choice -> node.checked; else -> false },
            focusVisible = focused && focusVisible,
        )
    }

    public var compositionCount: Long = 0
        private set
    private var continuousAnimation=false
    /** Keep VSync for pending placement as well as visible indeterminate animations. */
    /** True for an active pager or continuous motion, independently of dirty scene work. */
    public val animationActive:Boolean get()=!closed && (lazyLists.values.any { it.pager?.needsFrame == true } || theme.motionEnabled && continuousAnimation)
    public val needsAnimationFrame:Boolean get()=!closed && (dirty || layoutDirty || recomposeGroups.values.any { it.dirty } || animationActive)

    public var layoutCount: Long = 0
        private set
    public var subtreeCompositionCount: Long = 0
        private set
    public var drawCount: Long = 0
        private set

    private var content: UiScope.() -> Unit = {}
    private val overlays=ArrayList<UiNode>()
    private var contentNodes: List<UiNode> = emptyList()
    internal fun addOverlay(node: UiNode) {
        (composingGroups.lastOrNull()?.overlays ?: overlays).add(node)
    }
    private val anchorReads=HashMap<String,UiRect?>()
    internal fun anchorBounds(key:String):UiRect?=bounds(key).also{anchorReads[key]=it}

    private class SnapshotRead<T>(val read: () -> T, val value: T) {
        fun changed(): Boolean = read() != value
    }

    private val snapshotReads = ArrayList<SnapshotRead<*>>()
    private var composing = false
    private var preparedWidth = 0f
    private var preparedHeight = 0f
    private var preparedInsets = UiInsets()
    private var layoutContentHeight = 0f
    private var dirty = true
    private var drawDirty = true
    private val compositionReads = UiReadObserver { diagnostics?.record(UiDiagnosticReason.State); markDirty() }
    private val drawingReads = UiReadObserver { drawDirty = true; diagnostics?.record(UiDiagnosticReason.State) }
    private class RecomposeGroup(val path: String, val nodes: ArrayList<UiNode>, val reads: UiReadObserver) {
        var dirty = true
        var parent: RecomposeGroup? = null
        var compose: () -> List<UiNode> = { emptyList() }
        val remembered = HashSet<String>()
        val lazyLists = HashSet<String>()
        val groups = HashSet<String>()
        val effects = HashSet<String>()
        val snapshots = ArrayList<SnapshotRead<*>>()
        val overlays = ArrayList<UiNode>()
    }
    private val composingGroups = ArrayList<RecomposeGroup>()
    private fun recordInGroups(record: (RecomposeGroup) -> Unit) {
        var group = composingGroups.lastOrNull()
        while (group != null) { record(group); group = group.parent }
    }
    private val recomposeGroups = LinkedHashMap<String, RecomposeGroup>()
    private val usedRecomposeGroups = HashSet<String>()
    private var layoutDirty = true
    private var viewport = UiRect(0f, 0f, 0f, 0f)
    private var lastCaretKey: String? = null
    private var lastCaretSelection: TextRange? = null
    private var lastCaretText: String? = null
    private var lastCaretHandles = false
    private var root: UiNode =
        UiNode.Group("@root", Modifier, UiNode.Axis.Vertical, 0f, emptyList())
    private var placed: UiPlacement? = null
    private val flat = ArrayList<UiPlacement>()
    private val remembered = HashMap<String, UiState<*>>()
    private val usedRemembered = HashSet<String>()
    private val scroll = HashMap<String, Float>()
    private val lazyLists = LinkedHashMap<String, UiLazyRuntime>()
    private val usedLazyLists = HashSet<String>()
    private val springs = HashMap<String, UiSpring>()
    internal val windowSize:com.mcal.ui.geometry.Size get()=com.mcal.ui.geometry.Size(viewport.width,viewport.height)
    internal val viewportHeight: Float
        get() = viewport.height

    private var inputFlat: List<UiPlacement> = emptyList()
    private var pendingFocus:String?=null
    internal fun focusAfterLayout(key:String){pendingFocus=key;invalidate()}
    private var modal: UiPlacement? = null
    private var modalReturnFocus:String?=null
    private var hoverKey: String? = null
    private var capturedKey: String? = null
    private var pointerId: Int? = null
    private var scrollKey: String? = null
    private var refreshKey: String? = null
    private var verticalDrag = false
    private var scrollCandidates: List<String> = emptyList()
    private var gestureKey:String?=null
    private var gestureModifier:Modifier?=null
    private var swipeDragging=false
    private var holdElapsed=0f
    private var holdFired=false
    private var sliderDragging = false
    public val isPointerActive: Boolean
        get() = pointerId != null

    private var startX = 0f
    private var startY = 0f
    private var lastY = 0f
    private var lastX = 0f
    private var dragging = false
    private val textFields =
        UiTextFields(
            this.measurer,
            textInput,
            ::invalidate,
            { setFocus(it, false) },
            ::panel,
            { layoutDirty = true },
        )
    private var animationTime = 0f

    /** Application-style content; composable calls are grouped by the NativeKit compiler. */
    @OptIn(com.mcal.ui.InternalUiApi::class)
    public fun setComposableContent(content: @Composable () -> Unit) {
        setContent { com.mcal.ui.runtime.internal.CompositionBridge.invokeContent(content) }
    }

    internal fun setContent(content: UiScope.() -> Unit) {
        check(!closed) { "Scene is closed" }
        this.content = content
        snapshotReads.clear()
        diagnostics?.record(UiDiagnosticReason.Content)
        markDirty()
    }

    /**
     * Runtime adapters observe immutable external state while composing content. Providers are
     * checked before preparation/input, including conflated A -> B -> A updates. The runtime needs
     * no polling coroutine or platform dependency.
     */
    public fun <T> readSnapshot(read: () -> T): T {
        check(composing) { "Snapshots must be read during composition" }
        return read().also { (composingGroups.lastOrNull()?.snapshots ?: snapshotReads).add(SnapshotRead(read, it)) }
    }

    private fun synchronizeSnapshots() {
        if (!dirty && snapshotReads.any { it.changed() }) { diagnostics?.record(UiDiagnosticReason.State); markDirty() }
        recomposeGroups.values.forEach { group -> if (group.snapshots.any { it.changed() }) { group.dirty = true; diagnostics?.record(UiDiagnosticReason.State, group.path) } }
    }

    public fun invalidate() {
        if (closed) return
        diagnostics?.record(UiDiagnosticReason.Unknown)
        markDirty()
    }
    private fun markDirty() {
        if (closed) return
        dirty = true
        layoutDirty = true
        drawDirty = true
    }

    public fun invalidateFontMetrics() {
        measurer.clear()
        textFields.invalidateMetrics()
        tooltipPresenter.clear()
        diagnostics?.record(UiDiagnosticReason.Resource)
        markDirty()
    }

    @Suppress("UNCHECKED_CAST")
    internal fun <T> remember(key: String, initial: () -> T): UiState<T> {
        usedRemembered.add(key)
        recordInGroups { it.remembered.add(key) }
        return remembered.getOrPut(key) { UiState(initial()) {} } as UiState<T>
    }

    internal fun recomposeNodes(path: String, compose: () -> List<UiNode>): List<UiNode> {
        usedRecomposeGroups.add(path)
        recordInGroups { it.groups.add(path) }
        val group = recomposeGroups.getOrPut(path) {
            RecomposeGroup(path, ArrayList(), UiReadObserver {
                recomposeGroups[path]?.dirty = true
                drawDirty = true
                diagnostics?.record(UiDiagnosticReason.State, path)
            })
        }
        group.parent = composingGroups.lastOrNull()
        group.compose = compose
        composeGroup(group)
        return group.nodes
    }

    private fun composeGroup(group: RecomposeGroup) {
        val previousComposing = composing
        group.dirty = false
        usedRemembered.removeAll(group.remembered)
        usedLazyLists.removeAll(group.lazyLists)
        usedRecomposeGroups.removeAll(group.groups)
        group.remembered.clear()
        group.lazyLists.clear()
        group.groups.clear()
        group.snapshots.clear()
        group.overlays.clear()
        usedEffects.removeAll(group.effects)
        group.effects.clear()
        composingGroups.add(group)
        try {
            composing = true
            val nodes = group.reads.observe(group.compose)
            group.nodes.clear()
            group.nodes.addAll(nodes)
            subtreeCompositionCount++
            layoutDirty = true
        } catch (error: Throwable) {
            group.dirty = true
            throw error
        } finally {
            composingGroups.removeAt(composingGroups.lastIndex)
            composing = previousComposing
        }
    }

    private fun forgetPrefix(prefix: String, forgetState: Boolean) {
        recomposeGroups.keys.filter { it.startsWith(prefix) }.forEach { key ->
            recomposeGroups.remove(key)?.reads?.close()
            usedRecomposeGroups.remove(key)
        }
        usedEffects.removeAll { it.startsWith(prefix) }
        pendingEffects.keys.removeAll { it.startsWith(prefix) }
        if (forgetState) {
            remembered.keys.removeAll { it.startsWith(prefix) }
            usedRemembered.removeAll { it.startsWith(prefix) }
            saveableProviders.keys.removeAll { it.startsWith(prefix) }
        }
    }

    internal fun lazyList(
        key: String,
        modifier: Modifier,
        gap: Float,
        state: LazyListState,
        provider: LazyListScope,
        axis: UiNode.Axis,
        pager: com.mcal.ui.pager.PagerState? = null,
        pageSize: com.mcal.ui.pager.PageSize = com.mcal.ui.pager.PageSize.Fill,
        userScrollEnabled: Boolean = true,
    ): UiNode {
        usedLazyLists.add(key)
        recordInGroups { it.lazyLists.add(key) }
        state.invalidate = { layoutDirty = true }
        val runtime =
            lazyLists[key]?.also { it.update(provider, state) }
                ?: UiLazyRuntime(
                        key,
                        provider,
                        state,
                        compose = { items, index, prefix ->
                            val entry = items.interval(index)
                            val nodes = recomposeNodes(prefix) {
                                UiScope(this, theme, prefix).compose { entry.content.invoke(this, index - entry.start) }.children.toList()
                            }
                            UiNode.Group(
                                prefix,
                                Modifier,
                                UiNode.Axis.Vertical,
                                0f,
                                nodes,
                            )
                        },
                        forget = { prefix -> forgetPrefix(prefix, forgetState = true) },
                        deactivate = { prefix -> forgetPrefix(prefix, forgetState = false) },
                    )
                    .also { lazyLists[key] = it }
        if (runtime.pager !== pager) runtime.pager?.detach()
        runtime.pager = pager
        runtime.pageSize = pageSize
        runtime.userScrollEnabled = userScrollEnabled
        pager?.attach(runtime)
        pager?.invalidate = ::invalidate
        return UiNode.LazyList(key, modifier, gap, runtime, axis)
    }

    /** Call on resize/insets changes and before input; units must match the canvas. */

    public fun prepare(
        width: Float,
        height: Float,
        insets: UiInsets = UiInsets(),
        minimumContentHeight: Float = 0f,
    ) {
        val frames = hostFrames
        if (frames == null || !frames.start(UiHostPhase.Prepare)) {
            prepareScene(width, height, insets, minimumContentHeight)
            return
        }
        try { prepareScene(width, height, insets, minimumContentHeight) }
        finally { frames.end(UiHostPhase.Prepare) }
    }

    private fun prepareScene(width: Float, height: Float, insets: UiInsets, minimumContentHeight: Float) {
        check(!closed) { "Scene is closed" }
        require(width.isFinite() && height.isFinite() && width >= 0f && height >= 0f)
        require(minimumContentHeight.isFinite() && minimumContentHeight >= 0f)
        synchronizeSnapshots()
        preparedWidth = width
        preparedHeight = height
        preparedInsets = insets
        if (layoutContentHeight != minimumContentHeight) {
            layoutContentHeight = minimumContentHeight
            layoutDirty = true
        }
        val next =
            UiRect(
                insets.left,
                insets.top,
                (width - insets.left - insets.right).coerceAtLeast(0f),
                (height - insets.top - insets.bottom).coerceAtLeast(0f),
            )
        val viewportChanged = next != viewport
        if (viewportChanged) {
            viewport = next
            layoutDirty = true
            dirty = true
            diagnostics?.record(UiDiagnosticReason.Viewport)
        }
        if (dirty) {
            // Clear before composition so a model update during composition is not lost.
            dirty = false
            usedRemembered.clear()
            usedEffects.clear()
            pendingEffects.clear()
            usedLazyLists.clear()
            usedRecomposeGroups.clear()
            snapshotReads.clear()
            overlays.clear()
            anchorReads.clear()
            val scope =
                try {
                    composing = true
                    compositionReads.observe { UiScope(this, theme).compose(content) }
                } catch (error: Throwable) {
                    dirty = true
                    throw error
                } finally {
                    composing = false
                }
            if (closed) return
            val keys = HashSet<String>()
            fun validate(node: UiNode) {
                require(node.key.isNotEmpty() && node.key != "@root" && keys.add(node.key)) {
                    "Duplicate or reserved UI key: ${node.key}"
                }
                if (node is UiNode.Group) node.children.forEach(::validate)
            }
            contentNodes = scope.children.toList()
            val nodes = contentNodes + overlays + recomposeGroups.values.filter { it.path in usedRecomposeGroups }.flatMap { it.overlays }
            try { nodes.forEach(::validate) } catch (error: Throwable) {
                dirty = true
                throw error
            }
            root =
                UiNode.Group(
                    "@root",
                    Modifier.height(viewport.height),
                    UiNode.Axis.Overlay,
                    0f,
                    nodes,
                )
            compositionCount++
            layoutDirty = true
        }
        // A state read inside a retained group invalidates only that group.
        for (group in recomposeGroups.values.toList()) {
            if (group.dirty && (group.path in usedRecomposeGroups || lazyLists.values.any { it.key in usedLazyLists && group.path.startsWith(it.prefix) })) composeGroup(group)
        }
        if (layoutDirty) {
            drawDirty = true
            root = UiNode.Group(
                "@root", Modifier.height(viewport.height), UiNode.Axis.Overlay, 0f,
                contentNodes + overlays + recomposeGroups.values.filter { group ->
                    group.path in usedRecomposeGroups || lazyLists.values.any { it.key in usedLazyLists && group.path.startsWith(it.prefix) }
                }.flatMap { it.overlays },
            )
            placed =
                UiLayout(measurer, theme, scroll, rightToLeft)
                    .layout(root, viewport, layoutContentHeight)
            flat.clear()
            fun collect(item: UiPlacement) {
                flat.add(item)
                item.children.forEach(::collect)
            }
            placed?.let(::collect)
            continuousAnimation=flat.any{p->
                (p.node is UiNode.Skeleton || (p.node is UiNode.CircularProgress && p.node.value==null)) &&
                    p.bounds.intersect(p.clip).intersect(viewport).let{it.width>0f && it.height>0f}
            }
            val previousModal=modal?.node?.key
            modal = flat.lastOrNull { it.node is UiNode.Dialog }
            if(previousModal==null && modal!=null)modalReturnFocus=focusedKey
            val inputs=ArrayList<UiPlacement>()
            fun collectInput(value:UiPlacement){inputs.add(value);if(!value.node.modifier.interceptsInput)value.children.forEach(::collectInput)}
            (modal ?: placed)?.let(::collectInput)
            inputFlat=inputs
            pendingFocus?.let{key->if(inputFlat.any{it.node.key==key}){pendingFocus=null;setFocus(key,reveal=false)}}
            if(focusedKey!=null && flat.any{it.node.key==focusedKey} && inputFlat.none{it.node.key==focusedKey})setFocus(inputFlat.firstOrNull{interactive(it.node)}?.node?.key,reveal=false)
            val keys = HashSet<String>()
            flat.forEach { require(keys.add(it.node.key)) { "Duplicate UI key: ${it.node.key}" } }
            lazyLists.entries.removeAll { (key, value) ->
                if (key in usedLazyLists) false
                else {
                    value.state.invalidate = {}
                    value.pager?.detach()
                    forgetPrefix(value.prefix, forgetState = true)
                    true
                }
            }
            remembered.keys.removeAll { key ->
                key !in usedRemembered && lazyLists.values.none { key.startsWith(it.prefix) }
            }
            saveableProviders.keys.retainAll(remembered.keys)
            springs.keys.retainAll(keys)
            scroll.keys.retainAll(keys)
            textFields.update(flat, focusedKey, theme, rightToLeft, viewport)
            if(previousModal!=null && modal==null){val restore=modalReturnFocus;modalReturnFocus=null;if(restore!=null && flat.any{it.node.key==restore && focusable(it.node)})setFocus(restore,false)}
            if (focusedKey != null && (focusedKey !in keys || flat.none{it.node.key==focusedKey && focusable(it.node)})) setFocus(null)
            if (
                capturedKey != null &&
                    (capturedKey !in keys && !dragging ||
                        modal != null && inputFlat.none { it.node.key == capturedKey })
            )
                cancelPointer()
            if (refreshKey != null && inputFlat.none { it.node.key == refreshKey }) cancelPointer()
            if (modal != null && focusedKey != null && inputFlat.none { it.node.key == focusedKey })
                setFocus(
                    inputFlat.firstOrNull { interactive(it.node) && enabled(it.node) }?.node?.key,
                )
            layoutCount++
            layoutDirty = false
            val focused = flat.firstOrNull { it.node.key == focusedKey }
            if (focused != null && !enabled(focused.node)) setFocus(null)
            else if (focused?.node is UiNode.TextField) {
                val selection = textFields.selection()
                val handles = textFields.hasTouchHandles()
                val changedCaret =
                    lastCaretKey == focusedKey &&
                        (selection != lastCaretSelection ||
                            focused.node.value != lastCaretText ||
                            handles != lastCaretHandles)
                if (viewportChanged || changedCaret) reveal(focused)
                lastCaretKey = focusedKey
                lastCaretSelection = selection
                lastCaretText = focused.node.value
                lastCaretHandles = handles
            } else {
                lastCaretKey = null
                lastCaretSelection = null
                lastCaretText = null
                lastCaretHandles = false
            }
            // Lazy headers and restored popovers may be composed before their first placement.
            // Recompose once after that placement; a stable anchor has no per-frame work.
            if(anchorReads.any{(key,value)->bounds(key)!=value})dirty=true
        }
        recomposeGroups.keys.filter { key ->
            key !in usedRecomposeGroups && lazyLists.values.none { key.startsWith(it.prefix) }
        }.forEach { key -> recomposeGroups.remove(key)?.reads?.close() }
        commitEffects()
        updateNativeSurfaces()
    }

    public fun bounds(key: String): UiRect? = flat.firstOrNull { it.node.key == key }?.bounds

    public fun hitTest(x: Float, y: Float): Boolean = hitTest(x, y, true)

    /** Overlays can leave their implicit root transparent to the underlying game interaction. */
    public fun hitTest(x: Float, y: Float, includeRoot: Boolean): Boolean =
        if (modal != null || textFields.hasPopup) viewport.contains(x, y)
        else
            textFields.handleContains(x, y) ||
                flat.any {
                    (includeRoot ||
                        it.node.key != "@root" && it.node.key != "@ui:viewport-scroll") &&
                        (interactive(it.node) || it.node is UiNode.Group && it.node.scrollable) &&
                        hit(it, x, y)
                }

    /** Full semantic label for a compact button whose visual label was ellipsized. */
    public fun truncatedLabelAt(x: Float, y: Float): String? {
        fun truncated(p: UiPlacement): Boolean = p.truncated || p.children.any(::truncated)
        val target =
            inputFlat.lastOrNull { it.node is UiNode.Button && hit(it, x, y) } ?: return null
        return (target.node as UiNode.Button).label.takeIf { truncated(target) }
    }

    /** Nested/modal clipping applies to tooltips just as it does to input. */
    public fun tooltipAt(x: Float, y: Float, includeFocused: Boolean = false): String? {
        val hover = inputFlat.lastOrNull {
            (it.node as? UiNode.Group)?.tooltip != null && hit(it, x, y)
        }
        if (hover != null) return (hover.node as UiNode.Group).tooltip
        val focused = focusedKey ?: return null
        if (!includeFocused) return null
        if (
            theme.tabStyle == com.mcal.ui.theme.UiTabStyle.Attached &&
                inputFlat.any {
                    it.node.key == focused && (it.node as? UiNode.Button)?.selected != null
                }
        )
            return null
        return inputFlat
            .lastOrNull { (it.node as? UiNode.Group)?.tooltip != null && descendant(it, focused) }
            ?.let { (it.node as UiNode.Group).tooltip }
    }

    /** Draws transient tooltip chrome through the same renderer-independent canvas as widgets. */
    public fun drawTooltip(
        canvas: UiCanvas,
        text: String,
        anchorX: Float,
        anchorY: Float,
    ): UiRect? = tooltipPresenter.draw(canvas, theme, viewport, text, anchorX, anchorY, rightToLeft)

    public fun semantics(): List<UiSemantics> = inputFlat.mapNotNull { p ->
        val n = p.node
        val role =
            when (n) {
                is UiNode.Dialog -> UiSemantics.Role.Dialog
                is UiNode.Text -> if(n.spanClick==null)UiSemantics.Role.Text else UiSemantics.Role.Button
                is UiNode.Button ->
                    if (n.selected == null) UiSemantics.Role.Button else UiSemantics.Role.Tab
                is UiNode.Toggle -> UiSemantics.Role.Switch
                is UiNode.Slider -> UiSemantics.Role.Slider
                is UiNode.TextField -> UiSemantics.Role.TextField
                is UiNode.Choice ->
                    if (n.radio) UiSemantics.Role.RadioButton else UiSemantics.Role.Checkbox
                is UiNode.Icon ->
                    if (n.description != null) UiSemantics.Role.Image else return@mapNotNull null
                is UiNode.Image ->
                    if (n.description != null) UiSemantics.Role.Image else return@mapNotNull null
                is UiNode.Group -> if (n.scrollable) UiSemantics.Role.ScrollView else return@mapNotNull null
                else -> return@mapNotNull null
            }
        val value =
            when (n) {
                is UiNode.Button -> n.selected?.toString()
                is UiNode.Toggle -> n.checked.toString()
                is UiNode.Slider -> n.value.toString()
                is UiNode.TextField -> if (n.visualTransformation.sensitive) null else textFields.editingState(n.key)?.text ?: n.value
                is UiNode.Choice -> n.checked.toString()
                else -> null
            }
        UiSemantics(
            n.key,
            role,
            label(n),
            enabled(n),
            focusedKey == n.key,
            value,
            p.bounds.intersect(p.clip),
            (n as? UiNode.TextField)?.readOnly == true,
            selected = (n as? UiNode.Button)?.selected,
            checked = when (n) { is UiNode.Toggle -> n.checked; is UiNode.Choice -> n.checked; else -> null },
            password = (n as? UiNode.TextField)?.visualTransformation?.sensitive == true,
            selection = if (n is UiNode.TextField) textFields.editingState(n.key)?.selection else null,
            composition = if (n is UiNode.TextField) textFields.editingState(n.key)?.composition else null,
            range = (n as? UiNode.Slider)?.let { UiSemanticsRange(it.value, it.range.start, it.range.endInclusive) },
            textGeometry = if (n is UiNode.TextField) textFields.accessibleGeometry(n.key) else null,
            actions = buildSet {
                if (focusable(n)) add(UiAccessibilityAction.Focus)
                if (interactive(n) && n !is UiNode.TextField && n !is UiNode.Slider) add(UiAccessibilityAction.Activate)
                if (n is UiNode.TextField) {
                    add(UiAccessibilityAction.SetSelection)
                    if (!n.readOnly) add(UiAccessibilityAction.SetText)
                }
                if (n is UiNode.Group && n.scrollable) addAll(listOf(UiAccessibilityAction.ScrollForward, UiAccessibilityAction.ScrollBackward))
                if (n is UiNode.Slider) addAll(listOf(UiAccessibilityAction.SetValue, UiAccessibilityAction.Increment, UiAccessibilityAction.Decrement))
            },
        )
    }

    /** Requests are revalidated against current declarations; removed, disabled and modal-hidden nodes reject them. */
    public fun performAccessibilityAction(request: UiAccessibilityRequest): Boolean {
        if (closed) return false
        prepareInput()
        val placement = inputFlat.firstOrNull { it.node.key == request.key } ?: return false
        val node = placement.node
        if (!enabled(node)) return false
        when (request.action) {
            UiAccessibilityAction.Focus -> { if (!focusable(node)) return false; setFocus(node.key) }
            UiAccessibilityAction.Activate -> { if (!interactive(node) || node is UiNode.TextField || node is UiNode.Slider) return false; activate(node) }
            UiAccessibilityAction.SetText -> {
                if (node !is UiNode.TextField || node.readOnly || request.text == null) return false
                setFocus(node.key)
                return textFields.replaceAccessible(request.text, request.selection)
            }
            UiAccessibilityAction.SetSelection -> {
                if (node !is UiNode.TextField || request.selection == null) return false
                setFocus(node.key)
                return textFields.select(request.selection.start, request.selection.end, request.affinity)
            }
            UiAccessibilityAction.SetValue, UiAccessibilityAction.Increment, UiAccessibilityAction.Decrement -> {
                if (node !is UiNode.Slider) return false
                val step = (node.range.endInclusive - node.range.start) / 20f
                val value = when (request.action) {
                    UiAccessibilityAction.Increment -> node.value + step
                    UiAccessibilityAction.Decrement -> node.value - step
                    else -> request.value ?: return false
                }
                if (!value.isFinite()) return false
                node.onChange(value.coerceIn(node.range.start, node.range.endInclusive))
                invalidate()
            }
            UiAccessibilityAction.ScrollForward, UiAccessibilityAction.ScrollBackward -> {
                val amount = placement.bounds.height * if (request.action == UiAccessibilityAction.ScrollForward) .8f else -.8f
                return scrollBy(node.key, amount)
            }
        }
        return true
    }

    public fun pointerDown(id: Int, x: Float, y: Float, source: UiInputMode = UiInputMode.Touch): Boolean {
        diagnostics?.record(UiDiagnosticReason.Input)
        useInputMode(source)
        prepareInput()
        if (pointerId != null || !x.isFinite() || !y.isFinite()) return false
        if (textFields.beginOverlay(id, x, y)) {
            pointerId = id
            capturedKey = focusedKey
            scrollCandidates = emptyList()
            scrollKey = null
            startX = x
            startY = y
            lastX = x
            lastY = y
            dragging = false
            sliderDragging = false
            return true
        }
        modal?.let { dialog ->
            if (!hit(dialog, x, y)) {
                (dialog.node as UiNode.Dialog).dismiss()
                invalidate()
                return true
            }
        }
        val target = inputFlat.lastOrNull { interactive(it.node) && hitInteractive(it, x, y) }
        refreshKey = inputFlat.lastOrNull {
            it.node is UiNode.Refresh && hit(it, x, y) &&
                (target == null || descendant(it, target.node.key))
        }?.node?.key
        val scrollers = inputFlat.filter {
            it.node is UiNode.Group &&
                it.node.scrollable &&
                ((it.node as? UiNode.LazyList)?.runtime?.userScrollEnabled != false) &&
                hit(it, x, y) &&
                (target == null || descendant(it, target.node.key))
        }
        val gesture=inputFlat.lastOrNull{(it.node.modifier.onHorizontalSwipe!=null || it.node.modifier.onLongClick!=null || it.node.modifier.onPressChange!=null) && hitInteractive(it,x,y) && (target==null || it.node.key==target.node.key || descendant(it,target.node.key))}
        if (target == null && scrollers.isEmpty() && gesture==null && refreshKey==null) {
            setFocus(null)
            return modal != null
        }
        pointerId = id
        gestureKey=gesture?.node?.key;gestureModifier=gesture?.node?.modifier;gestureModifier?.onPressChange?.invoke(true);swipeDragging=false;holdElapsed=0f;holdFired=false
        capturedKey = target?.node?.key
        target?.let{samplePointer(it,x,y,0)}
        scrollCandidates = scrollers.map { it.node.key }
        scrollKey = null
        startX = x
        startY = y
        lastY = y
        lastX = x
        dragging = false
        sliderDragging = false
        textFields.beginField(id, target, x, y)
        // A down inside a scrollable list is only a candidate tap. Do not focus/reveal an
        // editor, mutate an option or start expensive world/render work before direction wins.
        if (scrollers.isEmpty() && target?.node?.let(::takesPointerFocus) == true)
            setFocus(target?.node?.key, reveal = false)
        return true
    }

    private fun samplePointer(p:UiPlacement,x:Float,y:Float,phase:Int){p.node.modifier.onPointerSample?.invoke(((x-p.bounds.x)/p.bounds.width.coerceAtLeast(1f)).coerceIn(0f,1f),((y-p.bounds.y)/p.bounds.height.coerceAtLeast(1f)).coerceIn(0f,1f),phase)}
    public fun pointerMove(id: Int, x: Float, y: Float): Boolean {
        if (!x.isFinite() || !y.isFinite()) return false
        if(inputMode == UiInputMode.Pointer) hoverKey = inputFlat.lastOrNull { interactive(it.node) && hitInteractive(it, x, y) }?.node?.key
        if (pointerId != id) return false
        val target = flat.firstOrNull { it.node.key == capturedKey }
        if(target?.node?.modifier?.onPointerSample!=null){samplePointer(target,x,y,1);dragging=true;lastX=x;lastY=y;return true}
        if (textFields.move(x, y)) {
            dragging = true
            lastX = x
            lastY = y
            return true
        }
        if (!dragging) {
            val dx = abs(x - startX)
            val dy = abs(y - startY)
            if (maxOf(dx, dy) <= 8f) return true
            dragging = true
            val horizontal = dx > dy * 1.25f
            verticalDrag = !horizontal
            swipeDragging=horizontal && gestureModifier?.onHorizontalSwipe!=null && target?.node !is UiNode.Slider
            if(swipeDragging){capturedKey=null;gestureModifier?.onSwipeProgress?.invoke(x-startX);lastX=x;lastY=y;return true}
            sliderDragging = target?.node is UiNode.Slider && (horizontal || (target.node as UiNode.Slider).circular)
            if (target?.node?.modifier?.onDrag2D != null) {
                target.node.modifier.onDrag2D.invoke(x - lastX, y - lastY)
                lastX = x
                lastY = y
                return true
            }
            if (sliderDragging) setFocus(target?.node?.key, reveal = false)
            else {
                scrollKey = scrollCandidates.lastOrNull { key ->
                    val group = flat.firstOrNull { it.node.key == key }?.node as? UiNode.Group
                    group != null && (group.axis == UiNode.Axis.Horizontal) == horizontal
                }
                scrollKey?.let { key -> (flat.firstOrNull { it.node.key == key }?.node as? UiNode.LazyList)?.runtime?.pager?.beginGesture() }
                // Once scrolling owns the gesture, rebinding/recycling rows cannot revive its tap.
                capturedKey = null
            }
        }
        if(swipeDragging)gestureModifier?.onSwipeProgress?.invoke(x-startX)
        else if (target?.node?.modifier?.onDrag2D != null) {
            target.node.modifier.onDrag2D.invoke(x - lastX, y - lastY)
        } else if (sliderDragging && target?.node is UiNode.Slider) updateSlider(target, x, y)
        else
            scrollKey?.let { key ->
                val group = flat.firstOrNull { it.node.key == key }?.node as? UiNode.Group
                val delta =
                    if (group?.axis == UiNode.Axis.Horizontal)
                        (lastX - x) * if (rightToLeft) -1 else 1
                    else lastY - y
                dragScroll(key, delta)
            } ?: if (verticalDrag) refreshState()?.pull(y - lastY) else null
        lastY = y
        lastX = x
        return true
    }

    // Buttons remain keyboard-focusable while a pointer action preserves the active editor/IME.
    private fun takesPointerFocus(node: UiNode): Boolean =
        node.modifier.canFocus &&
            !(node is UiNode.Button && (node.keepPointerFocus || textFields.selection() != null))

    public fun pointerUp(id: Int, x: Float, y: Float): Boolean {
        if (pointerId != id) return false
        // Some backends coalesce motion into UP. A far-away release must never become a click.
        pointerMove(id, x, y)
        val target = flat.firstOrNull { it.node.key == capturedKey }
        if(target?.node?.modifier?.onPointerSample!=null){samplePointer(target,x,y,2);capturedKey=null;cancelPointer();return true}
        val textHandled = textFields.end(x, y)
        val click = !textHandled && !dragging && !holdFired && target != null && hitInteractive(target, x, y)
        val swipe=gestureModifier?.onHorizontalSwipe?.takeIf{swipeDragging && flat.any{it.node.key==gestureKey}}
        val distance=x-startX
        scrollKey?.let{key->val state=(flat.firstOrNull{it.node.key==key}?.node as? UiNode.LazyList)?.runtime?.state;if(dragging && state!=null && state.snapExtent>0){val offset=scroll[key] ?: 0f;val snapped=kotlin.math.round(offset/state.snapExtent)*state.snapExtent;scrollBy(key,snapped-offset)}}
        scrollKey?.let { key -> (flat.firstOrNull { it.node.key == key }?.node as? UiNode.LazyList)?.runtime?.pager?.endGesture() }
        val refresh = refreshState()
        cancelPointer(cancelRefresh = false)
        refresh?.release()
        swipe?.invoke(if(abs(distance)>=56f)distance else 0f)
        if (click) {
            if (takesPointerFocus(target.node)) setFocus(target.node.key, reveal = false)
            if (target.node is UiNode.Slider) updateSlider(target, x, y)
            else if(target.node is UiNode.Text && target.node.spanClick!=null){
                val n=target.node;val row=((y-target.bounds.y-n.modifier.padding)/n.style.lineHeight).toInt()
                val line=target.richText?.lines?.getOrNull(row)
                val origin=if(n.modifier.centered)target.bounds.x+(target.bounds.width-(line?.width ?: 0f))/2 else if(rightToLeft)target.bounds.right-n.modifier.padding-(line?.width ?: 0f)else target.bounds.x+n.modifier.padding
                n.spanClick.invoke(target.richText?.tagAt(x-origin,y-target.bounds.y-n.modifier.padding,n.style.lineHeight));invalidate()
            }else activate(target.node)
            if (target.node is UiNode.TextField && target.node.enabled) {
                textFields.tap(target, x, y)
                if (!target.node.readOnly) textInput?.requestKeyboard()
            }
        }
        return true
    }

    public fun cancelPointer(): Unit = cancelPointer(cancelRefresh = true)

    private fun cancelPointer(cancelRefresh: Boolean) {
        if (cancelRefresh) refreshState()?.cancel()
        refreshKey = null
        verticalDrag = false
        scrollKey?.let { key -> (flat.firstOrNull { it.node.key == key }?.node as? UiNode.LazyList)?.runtime?.pager?.endGesture(cancelled = true) }
        if(pointerId!=null)flat.firstOrNull{it.node.key==capturedKey}?.let{samplePointer(it,lastX,lastY,3)}
        gestureModifier?.onPressChange?.invoke(false)
        gestureModifier?.onSwipeProgress?.invoke(0f)
        gestureKey=null;gestureModifier=null;swipeDragging=false;holdElapsed=0f;holdFired=false
        textFields.cancelPress()
        pointerId = null
        if(inputMode == UiInputMode.Touch) hoverKey=null
        capturedKey = null
        scrollKey = null
        scrollCandidates = emptyList()
        dragging = false
        sliderDragging = false
    }

    public fun pointerExit() { hoverKey = null; invalidateDraw() }

    public fun pointerHover(x: Float, y: Float) {
        useInputMode(UiInputMode.Pointer)
        hoverKey = inputFlat.lastOrNull { interactive(it.node) && hitInteractive(it, x, y) }?.node?.key
        invalidateDraw()
    }

    public fun wheel(x: Float, y: Float, delta: Float): Boolean = scrollAt(x,y,0f,delta)

    /** Independent axes preserve precise trackpad motion through nested horizontal/vertical lists. */
    public fun scrollAt(x:Float,y:Float,dx:Float,dy:Float,precise:Boolean=false):Boolean {
        if(!listOf(x,y,dx,dy).all{it.isFinite()})return false
        prepareInput();useInputMode(UiInputMode.Pointer)
        fun axis(horizontal:Boolean,delta:Float):Boolean {
            if(delta==0f)return false
            for(p in inputFlat.asReversed())if(p.node is UiNode.Group && p.node.scrollable && (p.node.axis==UiNode.Axis.Horizontal)==horizontal && (p.node as? UiNode.LazyList)?.runtime?.userScrollEnabled != false && hit(p,x,y) && scrollBy(p.node.key,delta,!precise))return true
            return false
        }
        val horizontal=axis(true,dx);val vertical=axis(false,dy)
        val fallback=if(dx==0f && !vertical)axis(true,dy)else false
        return horizontal || vertical || fallback || modal!=null
    }

    public fun finishScroll() {
        lazyLists.values.forEach { it.pager?.endGesture() }
    }

    public fun scrollFocused(delta: Float): Boolean {
        if (!delta.isFinite()) return false
        prepareInput()
        val candidates = inputFlat.asReversed().filter { it.node is UiNode.Group && it.node.scrollable }
        val near = candidates.filter { focusedKey?.let { key -> descendant(it,key) } == true }
        for (p in near.ifEmpty { candidates }) if (scrollBy(p.node.key,delta,true)) return true
        return false
    }

    /** System back gestures dismiss the top modal before changing the application's navigation. */
    public val modalCount:Int get()=flat.count{it.node is UiNode.Dialog}
    public fun dismissModal():Boolean {
        prepareInput();val dialog=modal?.node as? UiNode.Dialog ?: return false
        dialog.dismiss?.invoke();invalidate();return true
    }

    public fun focus(key: String?, reveal: Boolean = true) {
        prepareInput()
        setFocus(key, reveal)
    }

    private fun setFocus(key: String?, reveal: Boolean = true) {
        if (focusedKey == key) return
        if (key != null && flat.any { it.node.key == key && (!it.node.modifier.canFocus || !enabled(it.node)) }) return
        if (key != null && flat.none { it.node.key == key }) {
            for (list in lazyLists.values.toList()) {
                val target = list.findNode(key) ?: continue
                list.pinnedIndex = target.first
                list.state.scrollToItem(target.first)
                prepare(preparedWidth, preparedHeight, preparedInsets, layoutContentHeight)
                break
            }
        }
        if (key != null && modal != null && inputFlat.none { it.node.key == key }) return
        focusedKey = key
        invalidateDraw()
        lazyLists.values.forEach { it.pinnedIndex = key?.let(it::indexOfNode) }
        val p = flat.firstOrNull { it.node.key == key }
        val n = p?.node
        textFields.focus(key.takeIf { n is UiNode.TextField && n.enabled })
        onTextFieldFocus(key.takeIf { n is UiNode.TextField && n.enabled })
        lastCaretKey = key.takeIf { n is UiNode.TextField && n.enabled }
        lastCaretSelection = textFields.selection()
        lastCaretText = (n as? UiNode.TextField)?.value
        lastCaretHandles = textFields.hasTouchHandles()
        if (p != null && reveal) reveal(p)
        updateNativeSurfaces()
    }

    public fun key(key: UiKey, shift: Boolean = false): Boolean = key(key, shift, false)

    /** Directional focus never edits a value merely because the user moves up or down a form. */
    public fun moveFocus(direction: FocusDirection, source: UiInputMode = UiInputMode.Keyboard): Boolean {
        useInputMode(source)
        prepareInput()
        if (direction == FocusDirection.Next || direction == FocusDirection.Previous)
            return key(UiKey.Tab, direction == FocusDirection.Previous, false, source)
        val current = inputFlat.firstOrNull { it.node.key == focusedKey }
        if (current == null || !focusable(current.node)) {
            val first = inputFlat.firstOrNull { focusable(it.node) } ?: return false
            setFocus(first.node.key)
            return true
        }
        val horizontal = direction == FocusDirection.Left || direction == FocusDirection.Right
        // Lazy rows/columns can reveal an item that has never been composed, without walking the
        // list.
        val lazy =
            inputFlat
                .asReversed()
                .firstOrNull {
                    val node = it.node as? UiNode.LazyList
                    node != null &&
                        node.axis ==
                            (if (horizontal) UiNode.Axis.Horizontal else UiNode.Axis.Vertical) &&
                        node.runtime.indexOfNode(current.node.key) != null
                }
                ?.node as? UiNode.LazyList
        if (lazy != null) {
            val runtime = lazy.runtime
            val index = runtime.indexOfNode(current.node.key) ?: return false
            fun controls(node: UiNode): List<UiNode> =
                if (focusable(node)) listOf(node)
                else if (node is UiNode.Group) node.children.flatMap(::controls) else emptyList()
            val peers = controls(runtime.item(index)).mapTo(HashSet()) { it.key }
            directionalNeighbor(current, inputFlat.filter { it.node.key in peers }, direction)
                ?.let {
                    setFocus(it.node.key)
                    return true
                }
            val backward = direction == FocusDirection.Up || direction == FocusDirection.Left
            var nextIndex = index + if (backward) -1 else 1
            while (nextIndex in 0 until runtime.provider.count) {
                val nextControls = controls(runtime.item(nextIndex))
                if (nextControls.isNotEmpty()) {
                    val keys = nextControls.mapTo(HashSet()) { it.key }
                    if (inputFlat.none { it.node.key in keys }) {
                        runtime.pinnedIndex = nextIndex
                        runtime.state.scrollToItem(nextIndex)
                        prepare(preparedWidth, preparedHeight, preparedInsets, layoutContentHeight)
                    }
                    val candidates = inputFlat.filter { it.node.key in keys }
                    val target =
                        candidates.minByOrNull {
                            if (horizontal)
                                abs(
                                    it.bounds.y + it.bounds.height * .5f -
                                        current.bounds.y -
                                        current.bounds.height * .5f,
                                )
                            else
                                abs(
                                    it.bounds.x + it.bounds.width * .5f -
                                        current.bounds.x -
                                        current.bounds.width * .5f,
                                )
                        } ?: return false
                    setFocus(target.node.key)
                    return true
                }
                nextIndex += if (backward) -1 else 1
            }
        }
        val target = directionalNeighbor(current, inputFlat, direction) ?: return false
        setFocus(target.node.key)
        return true
    }

    private fun focusable(node: UiNode): Boolean =
        node.modifier.canFocus && interactive(node) && enabled(node)

    /** Enter a sibling scene using the same geometry as movement within this scene. */
    public fun moveFocusFrom(direction: FocusDirection, origin: UiRect): Boolean {
        require(
            origin.x.isFinite() &&
                origin.y.isFinite() &&
                origin.width.isFinite() &&
                origin.height.isFinite() &&
                origin.width >= 0f &&
                origin.height >= 0f,
        )
        prepareInput()
        if (direction == FocusDirection.Next || direction == FocusDirection.Previous)
            return moveFocus(direction)
        val target = directionalNeighbor(origin, inputFlat, direction) ?: return false
        setFocus(target.node.key)
        return true
    }

    private fun directionalNeighbor(
        current: UiPlacement,
        candidates: List<UiPlacement>,
        direction: FocusDirection,
    ): UiPlacement? = directionalNeighbor(current.bounds, candidates, direction)

    private fun directionalNeighbor(
        from: UiRect,
        candidates: List<UiPlacement>,
        direction: FocusDirection,
    ): UiPlacement? {
        val horizontal = direction == FocusDirection.Left || direction == FocusDirection.Right
        var best: UiPlacement? = null
        var bestBeam = false
        var bestDistance = Float.POSITIVE_INFINITY
        for (candidate in candidates) {
            if (!focusable(candidate.node)) continue
            val to = candidate.bounds
            if (to.width <= 0f || to.height <= 0f) continue
            val dx = to.x + to.width * .5f - from.x - from.width * .5f
            val dy = to.y + to.height * .5f - from.y - from.height * .5f
            val major =
                when (direction) {
                    FocusDirection.Left -> -dx
                    FocusDirection.Right -> dx
                    FocusDirection.Up -> -dy
                    FocusDirection.Down -> dy
                    else -> return null
                }
            if (major <= .5f) continue
            val minor = if (horizontal) dy else dx
            val beam =
                if (horizontal) to.y < from.bottom && to.bottom > from.y
                else to.x < from.right && to.right > from.x
            val distance = major * major * 13f + minor * minor
            if (best == null || beam && !bestBeam || beam == bestBeam && distance < bestDistance) {
                best = candidate
                bestBeam = beam
                bestDistance = distance
            }
        }
        return best
    }

    /** Shoulder-button tab switching is independent of the currently focused field. */
    public fun selectAdjacentTab(forward: Boolean, source: UiInputMode = UiInputMode.Keyboard): Boolean {
        useInputMode(source)
        prepareInput()
        val strips=inputFlat.filter{it.node is UiNode.TabStrip}.mapNotNull{strip->
            val tabs=inputFlat.mapNotNull{p->(p.node as? UiNode.Button)?.takeIf{it.enabled && it.selected!=null && descendant(strip,it.key)}}
            if(tabs.isEmpty())null else strip to tabs
        }
        val targetStrip=strips.firstOrNull{(strip,_)->focusedKey?.let{descendant(strip,it)}==true} ?: strips.firstOrNull() ?: return false
        val tabs=targetStrip.second
        if (tabs.isEmpty()) return false
        val selected = tabs.indexOfFirst { it.selected == true }.coerceAtLeast(0)
        val target = tabs[(selected + if (forward) 1 else tabs.size - 1) % tabs.size]
        setFocus(target.key)
        activate(target)
        return true
    }

    public fun key(key: UiKey, shift: Boolean, control: Boolean, source: UiInputMode = UiInputMode.Keyboard): Boolean {
        diagnostics?.record(UiDiagnosticReason.Input, focusedKey)
        useInputMode(source)
        prepareInput()
        if (key == UiKey.Escape && modal != null) {
            (modal?.node as? UiNode.Dialog)?.dismiss?.invoke()
            invalidate()
            return true
        }
        if (key == UiKey.Tab) {
            if (moveLazyFocus(shift)) return true
            val candidates = inputFlat.filter { focusable(it.node) }
            if (candidates.isEmpty()) return false
            val current = candidates.indexOfFirst { it.node.key == focusedKey }
            val index =
                if (shift) {
                    if (current <= 0) candidates.lastIndex else current - 1
                } else (current + 1) % candidates.size
            setFocus(candidates[index].node.key)
            return true
        }
        val p = inputFlat.firstOrNull { it.node.key == focusedKey }
        if (p == null) return when (key) {
            UiKey.Up -> moveFocus(FocusDirection.Up, source)
            UiKey.Down -> moveFocus(FocusDirection.Down, source)
            UiKey.Left -> moveFocus(FocusDirection.Left, source)
            UiKey.Right -> moveFocus(FocusDirection.Right, source)
            else -> false
        }
        val n = p.node
        if (!enabled(n)) return false
        if (n.modifier.onKeyEvent?.invoke(com.mcal.ui.input.KeyEvent(key, shift, control)) == true)
            return true
        if (n is UiNode.TextField && textFields.key(key, shift, control)) return true
        if (
            n is UiNode.Button &&
                n.selected != null &&
                key in listOf(UiKey.Left, UiKey.Right, UiKey.Home, UiKey.End)
        ) {
            val strip =
                flat.asReversed().firstOrNull {
                    it.node is UiNode.TabStrip && descendant(it, n.key)
                }
            val parent = flat.firstOrNull { parent -> parent.children.any { it.node.key == n.key } }
            val tabs =
                (if (strip != null) flat.filter { descendant(strip, it.node.key) }
                    else parent?.children.orEmpty())
                    .mapNotNull { it.node as? UiNode.Button }
                    .filter { it.selected != null && it.enabled }
            val index = tabs.indexOf(n)
            if (index >= 0 && tabs.isNotEmpty()) {
                val next =
                    when (key) {
                        UiKey.Home -> tabs.first()
                        UiKey.End -> tabs.last()
                        else ->
                            tabs[
                                (index +
                                    if ((key == UiKey.Right) != rightToLeft) 1 else tabs.size - 1) %
                                    tabs.size]
                    }
                setFocus(next.key)
                activate(next)
                return true
            }
        }
        if (n is UiNode.Slider && key in listOf(UiKey.Left, UiKey.Right, UiKey.Home, UiKey.End)) {
            if (n.onStep != null && key in listOf(UiKey.Left, UiKey.Right)) {
                n.onStep.invoke(key == UiKey.Right)
                invalidate()
                return true
            }
            val step =
                (n.range.endInclusive - n.range.start) / if (n.steps > 0) n.steps + 1 else 100
            val value =
                when (key) {
                    UiKey.Home -> n.range.start
                    UiKey.End -> n.range.endInclusive
                    UiKey.Left -> n.value - step
                    else -> n.value + step
                }
            n.onChange(value.coerceIn(n.range))
            invalidate()
            return true
        }
        if (key == UiKey.Enter || key == UiKey.Space) {
            if(n is UiNode.TextField)return false
            if(keyboardPressedKey==n.key)return true
            keyboardPressedKey=n.key
            activate(n)
            return true
        }
        return when(key) {
            UiKey.Up -> moveFocus(FocusDirection.Up, source)
            UiKey.Down -> moveFocus(FocusDirection.Down, source)
            UiKey.Left -> moveFocus(FocusDirection.Left, source)
            UiKey.Right -> moveFocus(FocusDirection.Right, source)
            else -> false
        }
    }

    private fun moveLazyFocus(backward: Boolean): Boolean {
        val focused = focusedKey ?: return false
        for (list in lazyLists.values.toList()) {
            val current = list.indexOfNode(focused) ?: continue
            fun controls(node: UiNode): List<UiNode> =
                if (focusable(node)) listOf(node)
                else if (node is UiNode.Group) node.children.flatMap(::controls) else emptyList()
            val currentControls = controls(list.item(current))
            if (
                focused !=
                    (if (backward) currentControls.firstOrNull() else currentControls.lastOrNull())
                        ?.key
            )
                return false
            var index = current + if (backward) -1 else 1
            while (index in 0 until list.provider.count) {
                val next =
                    controls(list.item(index)).let {
                        if (backward) it.lastOrNull() else it.firstOrNull()
                    }
                if (next != null) {
                    if (flat.none { it.node.key == next.key }) {
                        list.pinnedIndex = index
                        list.state.scrollToItem(index)
                        prepare(preparedWidth, preparedHeight, preparedInsets, layoutContentHeight)
                    }
                    setFocus(next.key)
                    return true
                }
                index += if (backward) -1 else 1
            }
        }
        return false
    }

    public fun replaceText(value: String): Boolean {
        diagnostics?.record(UiDiagnosticReason.Input, focusedKey)
        prepareInput()
        return textFields.replaceAll(value)
    }

    public fun typeText(value: String): Boolean {
        diagnostics?.record(UiDiagnosticReason.Input, focusedKey)
        prepareInput()
        return textFields.type(value)
    }

    /** Explicit typing intent, separate from silent focus during ordinary form creation. */
    public fun requestKeyboard(): Boolean {
        prepareInput()
        val node =
            flat.firstOrNull { it.node.key == focusedKey }?.node as? UiNode.TextField
                ?: return false
        if (!node.enabled || node.readOnly) return false
        textInput?.requestKeyboard() ?: return false
        return true
    }

    /**
     * Platform preedit preview. Clearing it rolls back before the host sends committed characters.
     */
    public fun preeditText(text: String?, caret: Int = 0): Boolean {
        prepareInput()
        return textFields.preedit(text, caret)
    }

    public fun textSelection(): TextRange? = textFields.selection()

    public fun selectText(anchor: Int, caret: Int = anchor): Boolean {
        prepareInput()
        return textFields.select(anchor, caret)
    }

    public fun performTextAction(action: UiTextAction): Boolean {
        prepareInput()
        return textFields.action(action)
    }

    public fun longPress(): Boolean {
        prepareInput()
        if(textFields.longPress())return true
        val node=flat.firstOrNull{it.node.key==(capturedKey ?: focusedKey)}?.node
        val callback=gestureModifier?.onLongClick ?: node?.modifier?.onLongClick ?: return false
        callback();holdFired=true;dragging=true;capturedKey=null;return true
    }

    public fun contextMenuAt(x: Float, y: Float): Boolean {
        prepareInput()
        val gesture=inputFlat.lastOrNull{it.node.modifier.onLongClick!=null && hitInteractive(it,x,y)}
        if(gesture!=null){cancelPointer();gesture.node.modifier.onLongClick!!.invoke();return true}
        val p =
            flat.lastOrNull { it.node is UiNode.TextField && it.node.enabled && hit(it, x, y) }
                ?: return false
        return textFields.contextAt(p)
    }

    // Several committed events may arrive before the next rendered frame. Compose the latest
    // controlled value before applying another edit; never edit an obsolete UiNode snapshot.
    private fun prepareInput() {
        synchronizeSnapshots()
        if (dirty || layoutDirty || recomposeGroups.values.any { it.dirty })
            prepare(preparedWidth, preparedHeight, preparedInsets, layoutContentHeight)
    }

    public fun draw(canvas: UiCanvas, elapsedSeconds: Float = 1f / 60f) {
        val frames = hostFrames
        if (frames == null || !frames.start(UiHostPhase.Draw)) {
            drawScene(canvas, elapsedSeconds)
            return
        }
        try { drawScene(canvas, elapsedSeconds) }
        finally { frames.end(UiHostPhase.Draw) }
    }

    private fun drawScene(canvas: UiCanvas, elapsedSeconds: Float) {
        if (closed) return
        require(elapsedSeconds.isFinite() && elapsedSeconds >= 0f)
        if(pointerId!=null && !dragging && !holdFired && gestureModifier?.onLongClick!=null){
            holdElapsed+=elapsedSeconds.coerceIn(0f,.1f)
            if(holdElapsed>=.45f)longPress()
        }
        textFields.advanceLongPress(!dragging)
        lazyLists.values.forEach { it.pager?.advance(elapsedSeconds, theme.motionEnabled) }
        prepareInput()
        val p = placed ?: return
        if (theme.motionEnabled)
            animationTime = (animationTime + elapsedSeconds.coerceAtMost(.1f)) % 3600f
        canvas.pushClip(viewport)
        try {
            val colorText=emojiText.canvas(canvas,emojiImages)
            drawDirty = false
            drawCount++
            drawingReads.observe {
                drawNode(colorText, p, elapsedSeconds)
                textFields.drawOverlay(colorText)
            }
        } catch (error: Throwable) {
            drawDirty = true
            throw error
        } finally {
            canvas.popClip()
        }
    }

    private fun selectedTabBounds(placement: UiPlacement): UiRect? {
        val button = placement.node as? UiNode.Button
        if (button?.selected == true && button.tabIndicator) return placement.bounds
        for (child in placement.children) selectedTabBounds(child)?.let {
            return it
        }
        return null
    }

    private fun drawNode(canvas: UiCanvas, p: UiPlacement, dt: Float) {
        val visible = p.bounds.intersect(p.clip)
        if (visible.width <= 0f || visible.height <= 0f) return
        if (p.node.modifier.clipsToBounds) {
            canvas.pushClip(p.bounds)
            try {
                paintNode(canvas, p, dt)
            } finally {
                canvas.popClip()
            }
        } else paintNode(canvas, p, dt)
    }

    private fun paintNode(canvas: UiCanvas, p: UiPlacement, dt: Float) {
        val n = p.node
        val b = p.bounds
        val theme = n.localTheme ?: this.theme
        val colors = theme.colors
        val interaction =
            if(!enabled(n))0f
            else if (capturedKey == n.key && !dragging) 1f
            else if (keyboardPressedKey == n.key) 1f
            else if (focusVisible && focusedKey == n.key || inputMode == UiInputMode.Pointer && hoverKey == n.key) .35f else 0f
        val amount =
            if (interactive(n))
                springs
                    .getOrPut(n.key) { UiSpring() }
                    .advance(
                        interaction,
                        dt,
                        theme.springStiffness,
                        theme.springDamping,
                        theme.motionEnabled,
                    )
            else 0f
        when (n) {
            is UiNode.Skeleton -> com.mcal.ui.render.UiSkeletonPainter.draw(
                canvas, b, viewport, n.radius,
                n.color ?: com.mcal.ui.theme.UiColors.blend(colors.surfaceContainer, colors.onSurface, .07f),
                n.highlightColor ?: com.mcal.ui.theme.UiColors.blend(colors.surfaceContainer, colors.onSurface, .19f),
                animationTime, theme.motionEnabled,
            )
            is UiNode.Group -> {
                if (n is UiNode.Dialog && n.scrim ushr 24 !=0) canvas.roundRect(viewport, 0f, n.scrim)
                if (n is UiNode.TabStrip) {
                    if (theme.tabStyle == com.mcal.ui.theme.UiTabStyle.Attached) {
                        // Paint the rail around the selected tab: glass must be sampled once,
                        // just like the connected content panel, rather than tinted twice.
                        val active = selectedTabBounds(p)
                        val left = active?.x?.coerceIn(b.x, b.right) ?: b.right
                        val right = active?.right?.coerceIn(b.x, b.right) ?: b.right
                        if (left > b.x)
                            panel(
                                canvas,
                                UiRect(b.x, b.y, left - b.x, b.height),
                                0f,
                                colors.surface,
                            )
                        if (right < b.right)
                            panel(
                                canvas,
                                UiRect(right, b.y, b.right - right, b.height),
                                0f,
                                colors.surface,
                            )
                    } else
                        canvas.roundRect(
                            UiRect(b.x, b.bottom - 1f, b.width, 1f),
                            0f,
                            (colors.outline and 0x00ffffff) or 0x55000000,
                        )
                }
                if (n.card || n.surfaceColor != null)
                    if (n.modifier.hasLiquidGlass && theme.liquidGlass) canvas.glassRect(b, n.radius ?: theme.shapes.large, n.surfaceColor ?: colors.surfaceContainer)
                    else panel(
                        canvas,
                        b,
                        n.radius ?: theme.shapes.large,
                        n.surfaceColor ?: colors.surfaceContainer,
                    )
                if (n.scrollable) canvas.pushClip(b.inset(n.modifier.padding))
                try {
                    p.children.forEach { drawNode(canvas, it, dt) }
                } finally {
                    if (n.scrollable) canvas.popClip()
                }
                if (n.scrollable && p.scrollExtent > 0f && n !is UiNode.TabStrip && (n as? UiNode.LazyList)?.runtime?.state?.snapExtent?.let { it > 0f } != true) {
                    if (n.axis == UiNode.Axis.Horizontal) {
                        val width =
                            maxOf(24f, b.width * b.width / (b.width + p.scrollExtent))
                                .coerceAtMost(b.width)
                        val fraction = (scroll[n.key] ?: 0f) / p.scrollExtent
                        val x =
                            b.x + (b.width - width) * if (rightToLeft) 1f - fraction else fraction
                        canvas.roundRect(UiRect(x, b.bottom - 2f, width, 2f), 1f, colors.outline)
                    } else {
                        val h =
                            maxOf(24f, b.height * b.height / (b.height + p.scrollExtent))
                                .coerceAtMost(b.height)
                        val y = b.y + (b.height - h) * (scroll[n.key] ?: 0f) / p.scrollExtent
                        canvas.roundRect(
                            UiRect(if (rightToLeft) b.x + 2 else b.right - 5, y, 3f, h),
                            1.5f,
                            colors.outline,
                        )
                    }
                }
            }
            is UiNode.Text -> {
                val style = n.style
                if(p.richText!=null){
                    val first=((p.clip.y-b.y-n.modifier.padding)/style.lineHeight).toInt().coerceAtLeast(0)
                    val last=kotlin.math.ceil((p.clip.bottom-b.y-n.modifier.padding)/style.lineHeight).toInt().coerceAtMost(p.richText.lines.size)
                    for(i in first until last){val line=p.richText.lines[i]
                        val x=if(n.modifier.centered)b.x+(b.width-line.width)/2 else if(rightToLeft)b.right-n.modifier.padding-line.width else b.x+n.modifier.padding
                        val y=b.y+n.modifier.padding+i*style.lineHeight
                        line.runs.forEach{run->
                            val color=run.span.color ?: n.color ?: colors.onSurface
                            run.span.background?.let{canvas.roundRect(UiRect(x+run.x,y,run.width,style.lineHeight),3f,it)}
                            if(!run.span.hidden){
                                canvas.text(run.text,x+run.x,y,run.style,color)
                                if(run.span.underline)canvas.line(x+run.x,y+style.size*1.08f,x+run.x+run.width,y+style.size*1.08f,1f,color)
                                if(run.span.strike)canvas.line(x+run.x,y+style.size*.55f,x+run.x+run.width,y+style.size*.55f,1f,color)
                            }
                        }
                    }
                    drawFocus(canvas,p,amount)
                    return
                }
                p.lines.forEachIndexed { i, line ->
                    val x =
                        if (n.modifier.centered) b.x + (b.width - measurer.width(line, style)) / 2
                        else if (rightToLeft)
                            b.right - n.modifier.padding - measurer.width(line, style)
                        else b.x + n.modifier.padding
                    canvas.text(
                        line,
                        x,
                        b.y + n.modifier.padding + i * style.lineHeight,
                        style,
                        n.color ?: colors.onSurface,
                    )
                }
            }
            is UiNode.Button -> {
                if (n.selected != null && n.tabIndicator) {
                    if (theme.tabStyle == com.mcal.ui.theme.UiTabStyle.Attached) {
                        // The strip clips the extended lower corners, meeting the content flush.
                        canvas.pushClip(b)
                        try {
                            if (n.selected) {
                                val radius = minOf(6f, b.height / 3)
                                panel(
                                    canvas,
                                    UiRect(b.x, b.y, b.width, b.height + radius),
                                    radius,
                                    colors.surfaceContainer,
                                )
                            } else {
                                if (amount > .001f)
                                    canvas.roundRect(
                                        b,
                                        0f,
                                        (colors.primary and 0x00ffffff) or
                                            ((amount * 32).toInt().coerceIn(0, 32) shl 24),
                                    )
                                canvas.roundRect(
                                    UiRect(
                                        b.right - 1f,
                                        b.y + b.height * .25f,
                                        1f,
                                        b.height * .5f,
                                    ),
                                    .5f,
                                    (colors.outline and 0x00ffffff) or 0x55000000,
                                )
                            }
                            p.children.forEach { drawNode(canvas, it, dt) }
                            if (focusVisible && focusedKey == n.key)
                                canvas.roundRect(
                                    UiRect(
                                        b.x + 6f,
                                        b.y + 1f,
                                        (b.width - 12f).coerceAtLeast(0f),
                                        1f,
                                    ),
                                    .5f,
                                    colors.primary,
                                )
                        } finally {
                            canvas.popClip()
                        }
                        return
                    }
                    if (amount > .001f)
                        canvas.roundRect(
                            b.inset(2f),
                            theme.shapes.small,
                            (colors.primary and 0x00ffffff) or
                                ((amount * 44).toInt().coerceIn(0, 44) shl 24),
                        )
                    p.children.forEach { drawNode(canvas, it, dt) }
                    if (n.selected) {
                        val indicatorWidth =
                            minOf(
                                (b.width - 24f).coerceAtLeast(0f),
                                maxOf(24f, measurer.width(n.label, theme.typography.label) + 16f),
                            )
                        canvas.roundRect(
                            UiRect(
                                b.x + (b.width - indicatorWidth) / 2,
                                b.bottom - 3f,
                                indicatorWidth,
                                3f,
                            ),
                            1.5f,
                            colors.primary,
                        )
                    }
                    drawFocus(canvas, p, amount)
                    return
                }
                val background =
                    when (n.kind) {
                        UiButtonStyle.Filled -> colors.primary
                        UiButtonStyle.Tonal -> colors.primaryContainer
                        UiButtonStyle.Text -> colors.surfaceContainer
                        UiButtonStyle.Outlined,
                        UiButtonStyle.Elevated -> colors.surfaceContainer
                    }
                val foreground =
                    when (n.kind) {
                        UiButtonStyle.Filled -> colors.onPrimary
                        UiButtonStyle.Tonal -> colors.onPrimaryContainer
                        UiButtonStyle.Text -> colors.primary
                        UiButtonStyle.Outlined,
                        UiButtonStyle.Elevated -> colors.primary
                    }
                if (n.kind != UiButtonStyle.Text || amount > 0f)
                    panel(
                        canvas,
                        b,
                        n.radius
                            ?: (theme.shapes.large +
                                (theme.shapes.pressed - theme.shapes.large) * amount),
                        if (n.enabled) UiColors.blend(background, foreground, amount * .12f)
                        else UiColors.blend(colors.surfaceContainer, colors.onSurface, .12f),
                    )
                if (n.kind == UiButtonStyle.Outlined) {
                    canvas.roundRect(b, n.radius ?: theme.shapes.large, colors.outline)
                    panel(
                        canvas,
                        b.inset(1f),
                        ((n.radius ?: theme.shapes.large) - 1f).coerceAtLeast(0f),
                        background,
                    )
                }
                if (p.children.isNotEmpty()) {
                    p.children.forEach { drawNode(canvas, it, dt) }
                    drawFocus(canvas, p, amount)
                    return
                }
                val lineHeight = theme.typography.label.lineHeight
                p.lines.forEachIndexed { index, line ->
                    textIn(
                        canvas,
                        line,
                        UiRect(
                            b.x + 12f,
                            b.y + (b.height - p.lines.size * lineHeight) / 2 + index * lineHeight,
                            (b.width - 24f).coerceAtLeast(0f),
                            lineHeight,
                        ),
                        theme.typography.label,
                        if (n.enabled) foreground else colors.onSurfaceVariant,
                        true,
                    )
                }
            }
            is UiNode.Space -> Unit
            is UiNode.Drawing -> n.onDraw(com.mcal.ui.graphics.drawscope.CanvasDrawScope(canvas, b))
            is UiNode.Divider -> canvas.roundRect(b, 0f, n.color ?: colors.outline)
            is UiNode.Icon -> {
                val glyph = n.image.glyph
                if (glyph != null) {
                    val size = minOf(b.width, b.height)
                    val style = UiTextStyle(size, size, fontFamily = n.image.fontFamily)
                    val glyphWidth = measurer.width(glyph, style)
                    val ink = measurer.inkBounds(glyph, style) ?: UiRect(0f, 0f, glyphWidth, size)
                    canvas.text(
                        glyph,
                        b.x + (b.width - ink.width) / 2 - ink.x,
                        b.y + (b.height - ink.height) / 2 - ink.y,
                        style,
                        n.tint ?: colors.onSurface,
                    )
                    return
                }
                val scale = minOf(b.width, b.height) / 24f
                val x = b.x + (b.width - scale * 24) / 2
                val y = b.y + (b.height - scale * 24) / 2
                for (stroke in n.image.strokes) for (index in 1 until stroke.size) {
                    val a = stroke[index - 1]
                    val c = stroke[index]
                    canvas.line(
                        x + a.first * scale,
                        y + a.second * scale,
                        x + c.first * scale,
                        y + c.second * scale,
                        1.8f * scale,
                        n.tint ?: colors.onSurface,
                    )
                }
            }
            is UiNode.Image -> {
                val image = n.image
                val ax =
                    when (n.alignment.horizontal) {
                        com.mcal.ui.layout.UiHorizontalAlignment.Start ->
                            if (rightToLeft) 1f else 0f
                        com.mcal.ui.layout.UiHorizontalAlignment.End -> if (rightToLeft) 0f else 1f
                        else -> .5f
                    }
                val ay =
                    when (n.alignment.vertical) {
                        com.mcal.ui.layout.UiVerticalAlignment.Top -> 0f
                        com.mcal.ui.layout.UiVerticalAlignment.Bottom -> 1f
                        else -> .5f
                    }
                var target = b
                var source = UiRect(0f, 0f, image.width.toFloat(), image.height.toFloat())
                when (n.contentScale) {
                    com.mcal.ui.widget.UiContentScale.Crop -> {
                        val aspect = b.width / b.height
                        if (image.width.toFloat() / image.height > aspect) {
                            val width = image.height * aspect
                            source =
                                UiRect(
                                    (image.width - width) * ax,
                                    0f,
                                    width,
                                    image.height.toFloat(),
                                )
                        } else {
                            val height = image.width / aspect
                            source =
                                UiRect(
                                    0f,
                                    (image.height - height) * ay,
                                    image.width.toFloat(),
                                    height,
                                )
                        }
                    }
                    com.mcal.ui.widget.UiContentScale.Fit -> {
                        val scale = minOf(b.width / image.width, b.height / image.height)
                        target =
                            UiRect(
                                b.x + (b.width - image.width * scale) * ax,
                                b.y + (b.height - image.height * scale) * ay,
                                image.width * scale,
                                image.height * scale,
                            )
                    }
                    com.mcal.ui.widget.UiContentScale.None -> {
                        target =
                            UiRect(
                                b.x + (b.width - image.width) * ax,
                                b.y + (b.height - image.height) * ay,
                                image.width.toFloat(),
                                image.height.toFloat(),
                            )
                    }
                    com.mcal.ui.widget.UiContentScale.FillHeight -> {
                        val scale = b.height / image.height
                        target =
                            UiRect(
                                b.x + (b.width - image.width * scale) * ax,
                                b.y,
                                image.width * scale,
                                b.height,
                            )
                    }
                    else -> Unit
                }
                canvas.image(image, target, n.tint, source, n.radius)
            }
            is UiNode.CircularProgress -> {
                val fraction = n.value ?: .72f
                val phase = if (n.value == null) animationTime * 180 else -90f
                val radius = (minOf(b.width, b.height) / 2 - 2).coerceAtLeast(0f)
                val segments = (fraction * 48).toInt()
                for (index in 0 until segments) {
                    val a = (phase + index * 360f / 48) * kotlin.math.PI / 180
                    val c = (phase + (index + 1) * 360f / 48) * kotlin.math.PI / 180
                    canvas.line(
                        b.x + b.width / 2 + cos(a).toFloat() * radius,
                        b.y + b.height / 2 + sin(a).toFloat() * radius,
                        b.x + b.width / 2 + cos(c).toFloat() * radius,
                        b.y + b.height / 2 + sin(c).toFloat() * radius,
                        4f,
                        colors.primary,
                    )
                }
            }
            is UiNode.Choice -> {
                val tint = if (n.enabled) colors.primary else colors.onSurfaceVariant
                val x = if (rightToLeft) b.right - 34f else b.x + 14f
                val y = b.y + (b.height - 20f) / 2
                canvas.roundRect(
                    UiRect(x, y, 20f, 20f),
                    if (n.radio) 10f else 3f,
                    if (n.checked) tint else colors.outline,
                )
                if (n.radio || !n.checked)
                    canvas.roundRect(
                        UiRect(x + 2, y + 2, 16f, 16f),
                        if (n.radio) 8f else 1f,
                        colors.surfaceContainer,
                    )
                if (n.checked) {
                    if (n.radio) canvas.roundRect(UiRect(x + 5, y + 5, 10f, 10f), 5f, tint)
                    else {
                        canvas.line(x + 4, y + 10, x + 8, y + 14, 2f, colors.onPrimary)
                        canvas.line(x + 8, y + 14, x + 16, y + 6, 2f, colors.onPrimary)
                    }
                }
                if (n.label.isNotEmpty() && b.width > 60f)
                    textIn(
                        canvas,
                        n.label,
                        UiRect(
                            if (rightToLeft) b.x else b.x + 48,
                            b.y,
                            (b.width - 48).coerceAtLeast(0f),
                            b.height,
                        ),
                        theme.typography.body,
                        if (n.enabled) colors.onSurface else colors.onSurfaceVariant,
                        false,
                    )
            }
            is UiNode.Toggle -> {
                if (!n.compact)
                    textIn(
                        canvas,
                        n.label,
                        UiRect(
                            if (rightToLeft) b.x + 68 else b.x + 8,
                            b.y,
                            (b.width - 76).coerceAtLeast(0f),
                            b.height,
                        ),
                        theme.typography.body,
                        colors.onSurface,
                        false,
                    )
                val track =
                    UiRect(
                        if (n.compact) b.x + (b.width - 52f) / 2f
                        else if (rightToLeft) b.x + 4 else b.right - 56,
                        b.y + (b.height - 32) / 2,
                        52f,
                        32f,
                    )
                canvas.roundRect(
                    track,
                    16f,
                    if (n.checked && n.enabled) colors.primary else colors.outline,
                )
                val checked = if (rightToLeft) !n.checked else n.checked
                canvas.roundRect(
                    UiRect(track.x + if (checked) 26 else 4, track.y + 4, 24f, 24f),
                    12f,
                    if (n.checked && n.enabled) colors.onPrimary else colors.surface,
                )
            }
            is UiNode.Slider -> {
                if(n.circular){
                    val cx=b.x+b.width/2;val cy=b.y+b.height/2;val radius=minOf(b.width,b.height)/2-5f
                    val fraction=((n.value-n.range.start)/(n.range.endInclusive-n.range.start)).coerceIn(0f,1f)
                    repeat(120){step->val a=step/120f*6.283185f-1.570796f;val z=(step+1)/120f*6.283185f-1.570796f
                        canvas.line(cx+kotlin.math.cos(a)*radius,cy+kotlin.math.sin(a)*radius,cx+kotlin.math.cos(z)*radius,cy+kotlin.math.sin(z)*radius,3f,if(step/120f<=fraction)colors.primary else colors.outline)
                    }
                    if(n.showThumb){val a=fraction*6.283185f-1.570796f;canvas.roundRect(UiRect(cx+kotlin.math.cos(a)*radius-6,cy+kotlin.math.sin(a)*radius-6,12f,12f),6f,colors.primary)}
                }else {
                if (n.showLabel)
                    textIn(
                        canvas,
                        n.label,
                        UiRect(b.x + 8, b.y, (b.width - 16).coerceAtLeast(0f), 28f),
                        theme.typography.body,
                        colors.onSurface,
                        false,
                    )
                val track =
                    UiRect(
                        b.x + 16,
                        if (n.showLabel) b.bottom - 24 else b.y + (b.height - 6f) / 2,
                        (b.width - 32).coerceAtLeast(0f),
                        6f,
                    )
                val f = ((n.value - n.range.start) / (n.range.endInclusive - n.range.start)).coerceIn(0f,1f)
                val style=n.style
                val origin=if(style?.fromZero==true && n.range.start<0 && n.range.endInclusive>0)-n.range.start/(n.range.endInclusive-n.range.start)else 0f
                canvas.roundRect(track, 4f, style?.trackColor ?: colors.primaryContainer)
                canvas.roundRect(
                    UiRect(
                        if (rightToLeft) track.right - track.width * maxOf(f,origin) else track.x+track.width*minOf(f,origin),
                        track.y,
                        track.width * kotlin.math.abs(f-origin),
                        track.height,
                    ),
                    4f,
                    if (n.enabled) style?.activeColor ?: colors.primary else colors.outline,
                )
                canvas.roundRect(
                    UiRect(
                        track.x + track.width * (if (rightToLeft) 1 - f else f) - (style?.thumbWidth ?: 4f)/2,
                        track.y+track.height/2-(style?.thumbHeight ?: 28f)/2,
                        style?.thumbWidth ?: 4f,
                        style?.thumbHeight ?: 28f,
                    ),
                    style?.thumbRadius ?: 2f,
                    style?.thumbColor ?: colors.primary,
                )
            }
            }
            is UiNode.TextField -> textFields.draw(canvas, p)
            is UiNode.Progress -> {
                val track = n.trackColor ?: colors.primaryContainer
                if (track ushr 24 != 0) canvas.roundRect(b, b.height / 2, track)
                canvas.roundRect(
                    UiRect(
                        if (rightToLeft) b.right - b.width * n.value else b.x,
                        b.y,
                        b.width * n.value,
                        b.height,
                    ),
                    b.height / 2,
                    n.color ?: colors.primary,
                )
            }
        }
        drawFocus(canvas, p, amount)
    }

    private fun drawFocus(canvas: UiCanvas, p: UiPlacement, amount: Float) {
        val node = p.node
        if (!focusVisible || focusedKey != node.key || !interactive(node) || node is UiNode.TextField) return
        val radius =
            if (node is UiNode.Button)
                node.radius
                    ?: (theme.shapes.large + (theme.shapes.pressed - theme.shapes.large) * amount)
            else theme.shapes.large
        canvas.strokeRoundRect(p.bounds, radius, 2f, theme.colors.primary)
        if (node is UiNode.Button && node.selected != null)
            canvas.strokeRoundRect(
                p.bounds.inset(2f),
                (radius - 2f).coerceAtLeast(0f),
                1f,
                theme.colors.onSurface,
            )
    }

    private fun textIn(
        canvas: UiCanvas,
        text: String,
        bounds: UiRect,
        style: UiTextStyle,
        color: Int,
        center: Boolean,
    ) {
        // Clip instead of shrinking touch targets or painting outside the control.
        canvas.pushClip(bounds)
        try {
            val width = measurer.width(text, style)
            val x =
                if (center) bounds.x + (bounds.width - width) / 2
                else if (rightToLeft) bounds.right - width else bounds.x
            canvas.text(text, x, bounds.y + (bounds.height - style.lineHeight) / 2, style, color)
        } finally {
            canvas.popClip()
        }
    }

    private fun hitInteractive(p: UiPlacement, x: Float, y: Float): Boolean {
        val modifier = p.node.modifier
        val inset = minOf(modifier.clickPadding, modifier.padding)
        return hit(p, x, y) && (inset == 0f || p.bounds.inset(inset).contains(x, y))
    }

    private fun hit(p: UiPlacement, x: Float, y: Float): Boolean =
        p.bounds.contains(x, y) && p.clip.contains(x, y) && (!(p.node is UiNode.Slider && (p.node as UiNode.Slider).circular) || run {
            val dx=x-(p.bounds.x+p.bounds.width/2);val dy=y-(p.bounds.y+p.bounds.height/2)
            kotlin.math.abs(kotlin.math.sqrt(dx*dx+dy*dy)-(minOf(p.bounds.width,p.bounds.height)/2-5f))<=16f
        })

    private fun enabled(n: UiNode): Boolean =
        when (n) {
            is UiNode.Button -> n.enabled
            is UiNode.Toggle -> n.enabled
            is UiNode.Slider -> n.enabled
            is UiNode.TextField -> n.enabled
            is UiNode.Choice -> n.enabled
            else -> true
        }

    private fun interactive(n: UiNode): Boolean =
        enabled(n) &&
            (n.key in nativeSurfaces || n is UiNode.Text && n.spanClick!=null || n.modifier.onPointerSample!=null || n.modifier.onTap!=null || n.modifier.onHorizontalSwipe!=null || n.modifier.onLongClick!=null || n.modifier.onDrag2D != null ||
                n is UiNode.Button ||
                n is UiNode.Toggle ||
                n is UiNode.Slider ||
                n is UiNode.TextField) || n is UiNode.Choice && n.enabled

    private fun label(n: UiNode): String =
        n.modifier.contentDescription
            ?: when (n) {
                is UiNode.Text -> n.text
                is UiNode.Dialog -> n.label
                is UiNode.Button -> n.label
                is UiNode.Toggle -> n.label
                is UiNode.Slider -> n.label
                is UiNode.TextField -> n.label
                is UiNode.Choice -> n.label
                is UiNode.Icon -> n.description.orEmpty()
                is UiNode.Image -> n.description.orEmpty()
                else -> ""
            }

    private fun activate(n: UiNode) {
        if (!enabled(n)) return
        n.modifier.onTap?.let{it();invalidate();return}
        if (n is UiNode.Button || n is UiNode.Toggle || n is UiNode.Choice) onActivation(n.key)
        when (n) {
            is UiNode.Text -> n.spanClick?.invoke(n.annotated?.spanStyles?.firstNotNullOfOrNull{it.item.tag})
            is UiNode.Button -> n.onClick()
            is UiNode.Toggle -> n.onChange(!n.checked)
            is UiNode.Choice -> n.onClick()
            else -> return
        }
        invalidate()
    }

    private fun panel(canvas: UiCanvas, bounds: UiRect, radius: Float, color: Int) {
        canvas.roundRect(bounds, radius, color)
    }

    private fun updateSlider(p: UiPlacement, x: Float, y: Float) {
        val n = p.node as? UiNode.Slider ?: return
        if (!n.enabled) return
        var f = ((x - p.bounds.x - 16) / (p.bounds.width - 32).coerceAtLeast(1f)).coerceIn(0f, 1f)
        if(n.circular){
            val angle=kotlin.math.atan2(y-(p.bounds.y+p.bounds.height/2),x-(p.bounds.x+p.bounds.width/2))+kotlin.math.PI.toFloat()/2
            f=((angle+2*kotlin.math.PI.toFloat())%(2*kotlin.math.PI.toFloat()))/(2*kotlin.math.PI.toFloat())
        }else if (rightToLeft) f = 1 - f
        if (n.steps > 0) f = floor(f * (n.steps + 1) + .5f) / (n.steps + 1)
        n.onChange(n.range.start + f * (n.range.endInclusive - n.range.start))
        invalidate()
    }

    private fun refreshState(): com.mcal.ui.PullToRefreshState? =
        (inputFlat.firstOrNull { it.node.key == refreshKey }?.node as? UiNode.Refresh)?.state

    private fun dragScroll(key: String, delta: Float) {
        val group = flat.firstOrNull { it.node.key == key }?.node as? UiNode.Group ?: return
        val vertical = group.axis == UiNode.Axis.Vertical
        var remaining = delta
        val refresh = if (vertical) refreshState() else null
        if (remaining > 0f && refresh?.isDragging == true)
            remaining += refresh.pull(-remaining)
        for (candidate in scrollCandidates.asReversed()) {
            val p = flat.firstOrNull { it.node.key == candidate } ?: continue
            val owner = p.node as? UiNode.Group ?: continue
            if (owner.axis != group.axis) continue
            val before = scroll[candidate] ?: 0f
            scrollBy(candidate, remaining)
            remaining -= (scroll[candidate] ?: 0f) - before
            if (abs(remaining) < .001f) break
        }
        if (vertical && remaining < 0f) refresh?.pull(-remaining)
    }

    private fun scrollBy(key: String, amount: Float, snap:Boolean=false): Boolean {
        val p = flat.firstOrNull { it.node.key == key } ?: return false
        val old = scroll[key] ?: 0f
        val state=(p.node as? UiNode.LazyList)?.runtime?.state
        val delta=if(snap && state!=null && state.snapExtent>0){val threshold=state.snapWheelThreshold.takeIf{it>0f} ?: state.snapExtent;val accumulated=state.wheelRemainder+amount;val steps=(accumulated/threshold).toInt();state.wheelRemainder=accumulated-steps*threshold;if(steps==0)return true;steps*state.snapExtent}else amount
        val value = (old + delta).coerceIn(0f, p.scrollExtent)
        if (old == value) return false
        val pager = (p.node as? UiNode.LazyList)?.runtime?.pager
        if (pager != null && !snap && !isPointerActive) pager.beginGesture(preciseScroll = true)
        scroll[key] = value
        (p.node as? UiNode.LazyList)?.runtime?.scrollAnchor(value)
        layoutDirty = true
        return true
    }

    private fun reveal(p: UiPlacement) {
        var fieldBounds = p.bounds
        var caret = if (p.node is UiNode.TextField) textFields.caretBounds(p.node.key) else null
        for (parent in flat.asReversed()) {
            val n = parent.node as? UiNode.Group ?: continue
            if (!n.scrollable || !descendant(parent, p.node.key)) continue
            val visible = parent.bounds.inset(n.modifier.padding).intersect(parent.clip)
            // Keep ordinary fields fully visible; oversized editors reveal the actual caret.
            // Only the scrolling axis matters. Cross-axis clipping (including float rounding
            // of fractional insets) must not turn a fitting field into a caret-only target.
            val oversized =
                if (n.axis == UiNode.Axis.Horizontal) fieldBounds.width > visible.width + .01f
                else fieldBounds.height > visible.height + .01f
            val target = if (caret != null && oversized) caret else fieldBounds
            val delta =
                if (n.axis == UiNode.Axis.Horizontal) {
                    val distance =
                        if (target.x < visible.x) target.x - visible.x
                        else if (target.right > visible.right) target.right - visible.right else 0f
                    distance * if (rightToLeft) -1 else 1
                } else if (target.y < visible.y) target.y - visible.y
                else if (target.bottom > visible.bottom) target.bottom - visible.bottom else 0f
            val before = scroll[n.key] ?: 0f
            if (scrollBy(n.key, delta)) {
                val consumed = (scroll[n.key] ?: 0f) - before
                val dx =
                    if (n.axis == UiNode.Axis.Horizontal) consumed * if (rightToLeft) 1 else -1
                    else 0f
                val dy = if (n.axis == UiNode.Axis.Horizontal) 0f else -consumed
                fieldBounds =
                    UiRect(
                        fieldBounds.x + dx,
                        fieldBounds.y + dy,
                        fieldBounds.width,
                        fieldBounds.height,
                    )
                caret = caret?.let { UiRect(it.x + dx, it.y + dy, it.width, it.height) }
            }
        }
    }

    private fun descendant(p: UiPlacement, key: String): Boolean =
        p.children.any { it.node.key == key || descendant(it, key) }
}
