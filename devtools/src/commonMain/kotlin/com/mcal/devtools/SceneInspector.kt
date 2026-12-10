package com.mcal.devtools

import com.mcal.rhi.GraphicsCacheDiagnostics
import com.mcal.rhi.GraphicsDevice
import com.mcal.rhi.GraphicsDiagnostics
import com.mcal.ui.geometry.UiRect
import com.mcal.ui.render.UiCanvas
import com.mcal.ui.runtime.*

public data class InspectorSnapshot(
    public val tree: UiDiagnosticTree,
    public val selectedKey: String?,
    public val events: List<UiDiagnosticEvent>,
    public val droppedEvents: Long,
    /** Null means this device does not expose SDK cache accounting. */
    public val graphics: GraphicsCacheDiagnostics?,
)

/** Local, opt-in and UI-thread confined. It never records node text or sends telemetry. */
public class SceneInspector(private val scene: UiScene, private val eventLimit: Int = 256) : AutoCloseable {
    init { require(eventLimit in 1..4096) }
    private val events = ArrayDeque<UiDiagnosticEvent>()
    private var localDropped = 0L
    private val droppedBaseline = scene.droppedDiagnosticEvents
    private var selected: String? = null
    private var closed = false
    private val observer = scene.observeDiagnostics { event ->
        if (events.size == eventLimit) { events.removeFirst(); if (localDropped < Long.MAX_VALUE) localDropped++ }
        events.addLast(event)
    }
    public fun snapshot(device: GraphicsDevice? = null, maximumNodes: Int = 4096): InspectorSnapshot {
        check(!closed)
        scene.drainDiagnostics()
        val tree = scene.diagnosticTree(maximumNodes)
        if (!tree.truncated && selected != null && tree.nodes.none { it.key == selected }) selected = null
        return InspectorSnapshot(tree, selected, events.toList(), saturatedAdd(localDropped, (scene.droppedDiagnosticEvents - droppedBaseline).coerceAtLeast(0)),
            (device as? GraphicsDiagnostics)?.cacheDiagnostics())
    }
    public fun select(key: String?) { check(!closed); selected = key }
    /** Select the topmost visible placement from the current bounded snapshot. */
    public fun selectAt(x: Float, y: Float, maximumNodes: Int = 4096): String? {
        require(x.isFinite() && y.isFinite()); val tree = snapshot(maximumNodes = maximumNodes).tree
        return tree.nodes.lastOrNull { it.bounds.intersect(it.clip).contains(x, y) }?.key.also { selected = it }
    }
    public fun selectedBounds(maximumNodes: Int = 4096): UiRect? =
        snapshot(maximumNodes = maximumNodes).tree.nodes.firstOrNull { it.key == selected }?.let { it.bounds.intersect(it.clip) }
    public fun drawSelection(canvas: UiCanvas, color: Int = 0xff00aaff.toInt(), width: Float = 2f) {
        require(width.isFinite() && width > 0)
        selectedBounds()?.let { canvas.strokeRoundRect(it, 0f, width, color) }
    }
    override fun close() { if (!closed) { closed = true; observer.close(); events.clear(); selected = null } }
}
private fun saturatedAdd(a: Long, b: Long): Long = if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
