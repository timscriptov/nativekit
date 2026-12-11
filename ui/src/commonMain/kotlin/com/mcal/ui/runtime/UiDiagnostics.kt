package com.mcal.ui.runtime

import com.mcal.ui.geometry.UiRect

/** Observed causes, not a reconstruction of every internal invalidation path. */
public enum class UiDiagnosticReason { State, Content, Layout, Draw, Viewport, Resource, Input, Unknown }
public data class UiDiagnosticEvent(public val reason: UiDiagnosticReason, public val key: String? = null)
public data class UiDiagnosticNode(
    public val key: String, public val type: String, public val parentKey: String?,
    public val bounds: UiRect, public val clip: UiRect,
)
public data class UiDiagnosticTree(
    public val nodes: List<UiDiagnosticNode>, public val truncated: Boolean,
    public val compositionDirty: Boolean, public val layoutDirty: Boolean, public val drawDirty: Boolean,
)

/** UI-thread-only, bounded queue. Callbacks run only during an explicit drain outside scene work. */
internal class UiDiagnosticState {
    private val observers = LinkedHashMap<Long, (UiDiagnosticEvent) -> Unit>()
    private val events = ArrayDeque<UiDiagnosticEvent>()
    private var next = 0L
    private var delivering = false
    var dropped: Long = 0; private set
    fun subscribe(callback: (UiDiagnosticEvent) -> Unit): AutoCloseable {
        check(observers.size < 8) { "Too many UI diagnostic observers" }
        check(next < Long.MAX_VALUE); val id = ++next; observers[id] = callback
        return AutoCloseable { observers.remove(id); if (observers.isEmpty()) events.clear() }
    }
    fun record(reason: UiDiagnosticReason, key: String? = null) {
        if (observers.isEmpty()) return
        if (events.size == 512) { events.removeFirst(); if (dropped < Long.MAX_VALUE) dropped++ }
        events.addLast(UiDiagnosticEvent(reason, key?.takeIf { it.length <= 1024 }))
    }
    fun drain(): Int {
        check(!delivering) { "Recursive diagnostic drain" }
        delivering = true
        var delivered = 0
        try {
            // A callback may queue more events; defer those to the next explicit drain.
            repeat(events.size) {
                val event = events.removeFirstOrNull() ?: return@repeat
                for (id in observers.keys.toList()) {
                    try { observers[id]?.invoke(event) } catch (_: Exception) { observers.remove(id) }
                }
                delivered++
            }
        } finally { delivering = false }
        return delivered
    }
    fun close() { observers.clear(); events.clear() }
}
