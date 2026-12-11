package com.mcal.ui.runtime

import com.mcal.ui.geometry.UiRect
import com.mcal.text.*
import com.mcal.ui.render.UiTextLayout
import com.mcal.ui.input.*
import com.mcal.ui.layout.UiEditableLines
import com.mcal.ui.layout.UiPlacement
import com.mcal.ui.render.UiCanvas
import com.mcal.ui.render.UiTextMeasurer
import com.mcal.ui.text.TextRange
import com.mcal.ui.text.UiTextEditor
import com.mcal.ui.text.font.FontStyle
import com.mcal.ui.text.input.TextFieldValue
import com.mcal.ui.theme.UiTextStyle
import com.mcal.ui.theme.UiTheme
import com.mcal.ui.widget.UiNode
import kotlin.math.abs
import kotlin.math.floor
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * One editing owner for all TextFields in a scene; the application still controls their Strings.
 */
internal class UiTextFields(
    private val measure: UiTextMeasurer,
    private val input: UiTextInput?,
    private val changed: () -> Unit,
    private val requestFocus: (String) -> Unit,
    private val panel: (UiCanvas, UiRect, Float, Int) -> Unit,
    private val layoutChanged: () -> Unit,
) {
    private val editors = HashMap<String, UiTextEditor>()
    private val placements = HashMap<String, UiPlacement>()
    private val declaredValues = HashMap<String, TextFieldValue>()
    private val emittedValues = HashMap<String, TextFieldValue>()

    private data class Lines(
        val text: String,
        val width: Float,
        val style: UiTextStyle,
        val rows: List<UiEditableLines.Line>,
    )

    private val layouts = HashMap<String, Lines>()
    private data class Shaped(val text: String, val width: Float?, val style: UiTextStyle, val singleLine: Boolean, val version: Any?, val options: TextLayoutOptions, val layout: UiTextLayout, val rows: List<UiEditableLines.Line>, val tops: List<Float>, val heights: List<Float>)
    private val shaped = LinkedHashMap<String, Shaped>()
    private fun shaped(node: UiNode.TextField, text: String, width: Float, editor: UiTextEditor): UiTextLayout? {
        val style = theme.typography.body
        val limit = if (node.singleLine) null else width.coerceAtLeast(1f)
        val annotated=node.editingValue?.annotatedString?.takeIf { it.text==text && !node.visualTransformation.sensitive }
        val spans=annotated?.spanStyles?.filter { it.item.fontStyle!=null || it.item.emphasized || it.item.monospace }?.map { span ->
            Triple(editor.snap(text,span.start),editor.snap(text,span.end,after=true),span.item)
        }.orEmpty()
        val boundaries=(spans.flatMap { listOf(it.first,it.second) }+listOf(0,text.length)).distinct().sorted()
        val runs=boundaries.zipWithNext().mapNotNull { (start,end) ->
            val active=spans.filter { it.first<=start && it.second>=end }
            if(active.isEmpty())null else {
                var italic:Boolean?=null;var family:String?=null;var weight:Int?=null
                for(span in active){span.third.fontStyle?.let { italic=it==FontStyle.Italic };if(span.third.emphasized)weight=700;if(span.third.monospace)family="mono"}
                TextFontRun(start,end,family=family,weight=weight,italic=italic)
            }
        }
        val options=TextLayoutOptions(fontRuns=runs)
        shaped[node.key]?.let { old ->
            if (old.text == text && old.width == limit && old.style == style && old.singleLine == node.singleLine && old.version == measure.layoutVersion && old.options==options) return old.layout
            shaped.remove(node.key)?.layout?.close()
        }
        val layout = measure.editingLayout(text, style, limit, node.singleLine, options) ?: return null
        if (shaped.size >= 64) shaped.remove(shaped.keys.first())?.layout?.close()
        val rows=shapedRows(layout)
        shaped[node.key] = Shaped(text, limit, style, node.singleLine, measure.layoutVersion, options, layout,
            rows.map { it.first }, rows.map { it.second.first }, rows.map { it.second.second })
        return layout
    }
    private fun shapedRows(layout: UiTextLayout): List<Pair<UiEditableLines.Line,Pair<Float,Float>>> {
        val rows = mutableMapOf<Float, Triple<Int,Int,Float>>()
        for (offset in layout.graphemeBoundaries) for (affinity in CaretAffinity.entries) {
            val caret = layout.caret(offset, affinity)
            val old = rows[caret.y]
            rows[caret.y] = Triple(minOf(old?.first ?: offset, offset),maxOf(old?.second ?: offset, offset),maxOf(old?.third ?: caret.height,caret.height))
        }
        return rows.entries.sortedBy { it.key }.map { UiEditableLines.Line(it.value.first,it.value.second) to (it.key to it.value.third) }.ifEmpty { listOf(UiEditableLines.Line(0,0) to (0f to layout.style.lineHeight)) }
    }
    private var focused: String? = null
    private var theme = UiTheme()
    private var rtl = false
    private var viewport = UiRect(0f, 0f, 0f, 0f)
    private var press: Press? = null
    private var popup: Popup? = null
    private var lastSnapshot: UiTextEditingState? = null
    private var lastBounds: UiRect? = null
    private data class HostOptions(val sensitive: Boolean, val singleLine: Boolean, val readOnly: Boolean)
    private var lastOptions: HostOptions? = null
    private var lastHandlesVisible = false
    private var lastPopupBounds: UiRect? = null
    private var menuRequested = false
    val hasPopup: Boolean
        get() = popup != null

    private data class Press(
        val id: Int,
        val key: String?,
        val x: Float,
        val y: Float,
        val at: TimeMark = TimeSource.Monotonic.markNow(),
        val handle: Int? = null,
        val offsetX: Float = 0f,
        val offsetY: Float = 0f,
        val menuItem: Int? = null,
        val isMenu: Boolean = false,
        var selected: Boolean = false,
    )

    private data class Popup(val bounds: UiRect, val actions: List<UiTextAction>, val key: String)

    private data class Geometry(
        val area: UiRect,
        val rows: List<UiEditableLines.Line>,
        val displayed: String,
        val first: Int,
        val scroll: Float,
        val layout: UiTextLayout? = null,
        val affinity: CaretAffinity = CaretAffinity.After,
        val tops: List<Float> = emptyList(),
        val heights: List<Float> = emptyList(),
    ) {
        val firstY: Float get() = tops.getOrNull(first) ?: first * (layout?.style?.lineHeight ?: 0f)
    }

    private data class Handle(
        val endpoint: Int,
        val x: Float,
        val y: Float,
        val stemX: Float,
        val stemY: Float,
    )

    fun update(
        values: List<UiPlacement>,
        selected: String?,
        theme: UiTheme,
        rtl: Boolean,
        viewport: UiRect,
    ) {
        this.theme = theme
        this.rtl = rtl
        this.viewport = viewport
        placements.clear()
        for (p in values) if (p.node is UiNode.TextField) {
            placements[p.node.key] = p
            val e = editor(p.node)
            val reconciledText = e.text != p.node.value
            e.reconcile(p.node.value)
            val value = p.node.editingValue
            if (value != null) {
                val previous = declaredValues.put(p.node.key, value)
                // Styling acknowledgements must not reset pending native selection edits.
                if (
                    reconciledText ||
                        previous == null ||
                        previous.text != value.text ||
                        previous.selection != value.selection
                )
                    e.select(value.selection.start, value.selection.end)
                if (reconciledText || previous == null || previous.composition != value.composition)
                    e.setComposition(value.composition)
                if (reconciledText || previous != value) emittedValues[p.node.key] = value
            } else {
                declaredValues.remove(p.node.key)
                emittedValues.remove(p.node.key)
            }
        }
        editors.keys.retainAll(placements.keys)
        layouts.keys.retainAll(placements.keys)
        shaped.keys.filter { it !in placements }.forEach { shaped.remove(it)?.layout?.close() }
        declaredValues.keys.retainAll(placements.keys)
        emittedValues.keys.retainAll(placements.keys)
        if (focused != selected) focus(selected)
        sync()
    }

    fun invalidateMetrics() {
        layouts.clear()
        shaped.values.toList().forEach { it.layout.close() }
        shaped.clear()
    }

    private fun editor(node: UiNode.TextField) =
        editors.getOrPut(node.key) {
            UiTextEditor(node.value) { text ->
                measure.editingLayout(text, theme.typography.body, null, true)?.use { it.graphemeBoundaries.toList() }
            }
        }

    private fun active(): Pair<UiPlacement, UiTextEditor>? {
        val p = focused?.let(placements::get) ?: return null
        return p to editor(p.node as UiNode.TextField)
    }

    fun focus(key: String?) {
        if (focused == key) return
        active()?.let { (placement, editor) ->
            if (editor.composition != null) {
                editor.setComposition(null)
                notifyEditing(placement.node as UiNode.TextField, editor)
            }
        }
        closeMenu()
        focused = key
        lastSnapshot = null
        lastBounds = null
        lastOptions = null
        val pair = active()
        if (pair == null || !(pair.first.node as UiNode.TextField).enabled) input?.close()
        else {
            pair.second.newSession()
            sync()
        }
    }

    fun accessibleGeometry(key: String): com.mcal.ui.semantics.UiSemanticsTextGeometry? {
        val placement=placements[key] ?: return null
        val node=placement.node as UiNode.TextField
        if(node.visualTransformation.sensitive)return null
        val editor=editors[key] ?: return null
        val geometry=geometry(placement,editor)
        val layout=geometry.layout ?: return null
        val clip=geometry.area.intersect(placement.clip).intersect(viewport)
        val visible=ArrayList<com.mcal.ui.semantics.UiSemanticsGrapheme>()
        val lines=shaped[key]?.rows?.map { TextRange(it.start,it.end) }.orEmpty()
        if(clip.width<=0f||clip.height<=0f)return com.mcal.ui.semantics.UiSemanticsTextGeometry(emptyList(),lines=lines)
        val originX=geometry.area.x-geometry.scroll
        val originY=geometry.area.y-geometry.firstY
        for((start,end)in layout.graphemeBoundaries.zipWithNext()) {
            val after=layout.caret(start,CaretAffinity.After)
            val before=layout.caret(end,CaretAffinity.Before)
            val rectangles=layout.selection(start,end).ifEmpty { listOf(TextRect(after.x,after.y,0f,after.height)) }
            for(rect in rectangles) {
                val source=UiRect(originX+rect.x,originY+rect.y,rect.width,rect.height)
                if(source.bottom<=clip.y||source.y>=clip.bottom||source.right<clip.x||source.x>clip.right)continue
                val clipped=source.intersect(clip)
                if(clipped.height<=0f || clipped.width<=0f&&source.width>0f)continue
                if(visible.size>=8192)return com.mcal.ui.semantics.UiSemanticsTextGeometry(emptyList(),available=false,lines=lines)
                visible.add(com.mcal.ui.semantics.UiSemanticsGrapheme(start,end,clipped,
                    kotlin.math.abs(after.y-before.y)<.01f&&after.x>before.x))
            }
        }
        if(layout.text.isEmpty()||layout.text.endsWith('\n')||layout.text.endsWith('\r')) {
            val end=layout.caret(layout.text.length,CaretAffinity.After)
            val source=UiRect(originX+end.x,originY+end.y,0f,end.height)
            if(source.x>=clip.x&&source.x<=clip.right&&source.bottom>clip.y&&source.y<clip.bottom) {
                if(visible.size>=8192)return com.mcal.ui.semantics.UiSemanticsTextGeometry(emptyList(),available=false,lines=lines)
                visible.add(com.mcal.ui.semantics.UiSemanticsGrapheme(layout.text.length,layout.text.length,source.intersect(clip),false))
            }
        }
        val caret=layout.caret(editor.caret,editor.affinity)
        val caretSource=UiRect(originX+caret.x,originY+caret.y,0f,caret.height)
        val caretBounds=if(caretSource.x>=clip.x&&caretSource.x<=clip.right&&caretSource.bottom>clip.y&&caretSource.y<clip.bottom)caretSource.intersect(clip) else null
        return com.mcal.ui.semantics.UiSemanticsTextGeometry(visible,caret=caretBounds,caretOffset=editor.caret,affinity=editor.affinity,lines=lines)
    }

    fun editingState(key: String): UiTextEditingState? = editors[key]?.snapshot
    fun replaceAccessible(text: String, selection: TextRange?): Boolean {
        val (placement, editor) = active() ?: return false
        val node = placement.node as UiNode.TextField
        if (!node.enabled || node.readOnly) return false
        editor.select(0, editor.text.length)
        editor.replace(if (node.singleLine) text.replace("\r", "").replace("\n", "") else text)
        selection?.let { editor.select(it.start, it.end) }
        commit(node, editor)
        return true
    }

    fun selection(): TextRange? = active()?.second?.selection

    fun hasTouchHandles(): Boolean =
        focused?.let(editors::get)?.handlesVisible == true &&
            input?.supportsTouchSelection() == true

    /** Unclipped caret geometry for the document's bring-into-view calculation. */
    fun caretBounds(key: String): UiRect? {
        val p = placements[key] ?: return null
        val e = editors[key] ?: return null
        val geometry=geometry(p,e)
        val (x,y)=position(geometry,e.caret)
        val caretHeight=geometry.layout?.caret(e.caret,e.affinity)?.height ?: theme.typography.body.lineHeight
        val handleSpace =
            if (e.handlesVisible && input?.supportsTouchSelection() == true) 16f else 0f
        return UiRect(
            x - handleSpace / 2,
            y,
            2f + handleSpace,
            caretHeight + handleSpace,
        )
    }

    fun select(anchor: Int, caret: Int, affinity: CaretAffinity? = null): Boolean {
        val (_, e) = active() ?: return false
        e.select(anchor, caret)
        affinity?.let { e.affinity=it }
        e.handlesVisible = true
        sync()
        return true
    }

    private fun sync() {
        val (p, e) = active() ?: return
        val node = p.node as UiNode.TextField
        if (!node.enabled) return
        val options = HostOptions(node.visualTransformation.sensitive, node.singleLine, node.readOnly)
        if (lastOptions != null && lastOptions != options) e.newSession()
        notifyEditing(node, e)
        val snapshot = e.snapshot.copy(readOnly = node.readOnly)
        val handlesVisible = hasTouchHandles()
        if (
            lastSnapshot?.text != snapshot.text ||
                lastSnapshot?.selection != snapshot.selection ||
                lastHandlesVisible != handlesVisible
        )
            layoutChanged()
        lastHandlesVisible = handlesVisible
        if (snapshot != lastSnapshot || p.bounds != lastBounds || lastOptions != options) {
            input?.open(
                node.key,
                e.text,
                p.bounds,
                node.visualTransformation.sensitive,
                node.singleLine,
                node.readOnly,
            )
            input?.updateEditingState(
                node.key,
                snapshot,
                {
                    if (focused == node.key)
                        (placements[node.key]?.node as? UiNode.TextField)
                            ?.takeIf { it.enabled && !it.readOnly }
                            ?.onSubmit
                            ?.invoke()
                },
            ) { edit: UiTextEdit ->
                val value = edit.text
                val a = edit.selection.start
                val c = edit.selection.end
                val epoch = edit.epoch
                val sequence = edit.sequence
                val current = active()
                if (current?.first?.node?.key == node.key) {
                    val n = current.first.node as UiNode.TextField
                    val oldText = current.second.text
                    val rejected = n.readOnly && value != oldText
                    val selection = current.second.selection
                    if (
                        n.enabled &&
                            (n.readOnly ||
                                !n.singleLine ||
                                value.none { it == '\n' || it == '\r' }) &&
                            current.second.acceptNative(
                                if (rejected) oldText else value,
                                if (rejected) selection.start else a,
                                if (rejected) selection.end else c,
                                epoch,
                                sequence,
                                if (n.readOnly) null else edit.composition,
                            )
                    ) {
                        if (!rejected && oldText != value) {
                            n.onChange(value)
                            changed()
                        }
                        sync()
                    }
                }
            }
            lastSnapshot = snapshot
            lastBounds = p.bounds
            lastOptions = options
        }
        if (menuRequested && popup == null) {
            val b = selectionBounds(p, e)
            if (lastPopupBounds != b) {
                input?.showContextMenu(b)
                lastPopupBounds = b
            }
        }
    }

    private fun notifyEditing(node: UiNode.TextField, editor: UiTextEditor) {
        val declared = node.editingValue ?: return
        val value =
            if (declared.text == editor.text)
                declared.copy(selection = editor.selection, composition = editor.composition)
            else TextFieldValue(editor.text, editor.selection, editor.composition)
        if (value != declared && emittedValues[node.key] != value) {
            emittedValues[node.key] = value
            node.onEditingChange?.invoke(value)
            changed()
        }
    }

    private fun commit(node: UiNode.TextField, e: UiTextEditor) {
        node.onChange(e.text)
        changed()
        closeMenu()
        sync()
    }

    fun preedit(value: String?, caret: Int): Boolean {
        val (p, e) = active() ?: return false
        val node = p.node as UiNode.TextField
        if (
            !node.enabled ||
                node.readOnly ||
                node.singleLine && value?.any { it == '\n' || it == '\r' } == true
        )
            return false
        if (!e.preedit(value, caret)) return false
        commit(node, e)
        return true
    }

    fun replaceAll(value: String): Boolean {
        val (p, e) = active() ?: return false
        val node = p.node as UiNode.TextField
        if (!node.enabled || node.readOnly) return false
        e.select(0, e.text.length)
        e.replace(value)
        commit(node, e)
        return true
    }

    fun type(value: String): Boolean {
        val (p, e) = active() ?: return false
        val node = p.node as UiNode.TextField
        if (
            !node.enabled ||
                node.readOnly ||
                node.singleLine && value.any { it == '\n' || it == '\r' }
        )
            return false
        e.replace(value.replace("\r\n", "\n").replace('\r', '\n'))
        commit(node, e)
        return true
    }

    fun key(key: UiKey, extend: Boolean, control: Boolean): Boolean {
        val (p, e) = active() ?: return false
        val node = p.node as UiNode.TextField
        if (!node.enabled) return false
        val range = e.selection
        val geometry = if (!control && !(node.singleLine && key in setOf(UiKey.Up, UiKey.Down)) && key in setOf(UiKey.Left, UiKey.Right, UiKey.Up, UiKey.Down, UiKey.Home, UiKey.End)) geometry(p, e) else null
        geometry?.layout?.let { layout ->
            val direction = when (key) {
                UiKey.Left -> TextCaretDirection.Left
                UiKey.Right -> TextCaretDirection.Right
                UiKey.Up -> TextCaretDirection.Up
                UiKey.Down -> TextCaretDirection.Down
                UiKey.Home -> TextCaretDirection.LineStart
                else -> TextCaretDirection.LineEnd
            }
            val current = layout.caret(e.caret, e.affinity)
            val preferredX = e.preferredX ?: current.x
            val endpoints = if (!extend && !range.collapsed && key in setOf(UiKey.Left, UiKey.Right))
                listOf(layout.caret(range.start, e.affinity), layout.caret(range.end, e.affinity)) else emptyList()
            val target = if (endpoints.isEmpty()) layout.caretGraph.move(current, direction, preferredX)
                else if (key == UiKey.Left) endpoints.minWith(compareBy<TextCaret> { it.y }.thenBy { it.x })
                else endpoints.maxWith(compareBy<TextCaret> { it.y }.thenBy { it.x })
            e.move(target.offset, extend)
            e.affinity = target.affinity
            if (key == UiKey.Up || key == UiKey.Down) e.preferredX = preferredX
            e.handlesVisible = false
            closeMenu()
            notifyEditing(node, e)
            sync()
            return true
        }
        when (key) {
            UiKey.Left ->
                e.move(
                    if (!extend && !range.collapsed) range.min
                    else if (control) e.wordOffset(true)
                    else e.previous(e.caret),
                    extend,
                )
            UiKey.Right ->
                e.move(
                    if (!extend && !range.collapsed) range.max
                    else if (control) e.wordOffset(false) else e.next(e.caret),
                    extend,
                )
            UiKey.Home ->
                e.move(
                    if (control || node.singleLine || e.caret == 0) 0
                    else e.text.lastIndexOf('\n', e.caret - 1) + 1,
                    extend,
                )
            UiKey.End ->
                e.move(
                    if (control || node.singleLine) e.text.length
                    else e.text.indexOf('\n', e.caret).let { if (it < 0) e.text.length else it },
                    extend,
                )
            UiKey.Up,
            UiKey.Down -> {
                if (node.singleLine) return false
                val g = geometry(p, e)
                val index = lineAt(g.rows, e.caret)
                val target = (index + if (key == UiKey.Up) -1 else 1).coerceIn(0, g.rows.lastIndex)
                val x = prefixWidth(g.displayed, g.rows[index].start, e.caret)
                e.move(nearest(g, g.rows[target], x), extend)
            }
            UiKey.Backspace,
            UiKey.Delete -> {
                if (node.readOnly) return false
                e.delete(key == UiKey.Backspace, control)
                commit(node, e)
                return true
            }
            UiKey.Enter -> {
                if (node.readOnly) return false
                if (node.singleLine) node.onSubmit() else type("\n")
                return true
            }
            UiKey.Escape -> {
                if (!range.collapsed) {
                    e.select(e.caret)
                    closeMenu()
                } else return false
            }
            else -> return false
        }
        e.handlesVisible = false
        closeMenu()
        sync()
        return true
    }

    private fun actions(node: UiNode.TextField, e: UiTextEditor): List<UiTextAction> = buildList {
        if (e.text.isNotEmpty() && (e.selection.min != 0 || e.selection.max != e.text.length))
            add(UiTextAction.SelectAll)
        if (!e.selection.collapsed && !node.visualTransformation.sensitive) {
            add(UiTextAction.Copy)
            if (!node.readOnly) add(UiTextAction.Cut)
        }
        if (!node.readOnly && input?.canPaste() == true) add(UiTextAction.Paste)
    }

    fun action(action: UiTextAction): Boolean {
        val (p, e) = active() ?: return false
        val node = p.node as UiNode.TextField
        if (!node.enabled) return false
        if (node.readOnly && (action == UiTextAction.Cut || action == UiTextAction.Paste))
            return false
        when (action) {
            UiTextAction.SelectAll -> {
                e.select(0, e.text.length)
                e.handlesVisible = true
                sync()
            }
            UiTextAction.Copy ->
                if (!node.visualTransformation.sensitive && !e.selection.collapsed)
                    input?.copyText(e.text.substring(e.selection.min, e.selection.max)) {}
            UiTextAction.Cut ->
                if (!node.visualTransformation.sensitive && !e.selection.collapsed) {
                    val epoch = e.epoch
                    val selected = e.selection
                    var completed = false
                    input?.copyText(e.text.substring(selected.min, selected.max)) { success ->
                        if (!completed) {
                            completed = true
                            val current = active()
                            val currentNode = current?.first?.node as? UiNode.TextField
                            if (success && current != null && currentNode?.key == node.key && currentNode.enabled && !currentNode.readOnly &&
                                current.second.epoch == epoch && current.second.selection == selected) {
                                current.second.replace(""); commit(currentNode, current.second)
                            }
                        }
                    }
                }
            UiTextAction.Paste -> {
                val epoch = e.epoch
                val selected = e.selection
                var completed = false
                input?.paste { value ->
                    if (!completed) {
                        completed = true
                        val current = active()
                        val currentNode = current?.first?.node as? UiNode.TextField
                        if (current != null && currentNode?.key == node.key && currentNode.enabled && !currentNode.readOnly &&
                            current.second.epoch == epoch && current.second.selection == selected) type(value)
                    }
                }
            }
        }
        if (action != UiTextAction.SelectAll) closeMenu() else if (menuRequested) showMenu()
        return true
    }

    private fun showMenu() {
        val (p, e) = active() ?: return
        val node = p.node as UiNode.TextField
        sync()
        val b = selectionBounds(p, e)
        menuRequested = true
        lastPopupBounds = b
        if (input?.showContextMenu(b) == true) {
            popup = null
            return
        }
        val choices = actions(node, e)
        if (choices.isEmpty()) return
        val style = theme.typography.label
        val width =
            (choices.maxOf { measure.width(input?.actionLabel(it) ?: it.name, style) } + 32f)
                .coerceAtMost(viewport.width)
        val height = minOf(choices.size * 48f, viewport.height)
        val x = b.x.coerceIn(viewport.x, maxOf(viewport.x, viewport.right - width))
        val y =
            (if (b.y - 8f - height >= viewport.y) b.y - height - 8f else b.bottom + 8f).coerceIn(
                viewport.y,
                maxOf(viewport.y, viewport.bottom - height),
            )
        popup = Popup(UiRect(x, y, width, height), choices, node.key)
    }

    private fun closeMenu() {
        val wasOpen = popup != null || menuRequested
        popup = null
        menuRequested = false
        lastPopupBounds = null
        if (wasOpen) input?.hideContextMenu()
    }

    fun popupContains(x: Float, y: Float): Boolean = popup?.bounds?.contains(x, y) == true

    fun handleContains(x: Float, y: Float): Boolean =
        viewport.contains(x, y) &&
            active()?.let {
                handles(it.first, it.second).any { h -> abs(x - h.x) <= 18f && abs(y - h.y) <= 20f }
            } == true

    fun beginOverlay(id: Int, x: Float, y: Float): Boolean {
        popup?.let { menu ->
            press =
                Press(
                    id,
                    menu.key,
                    x,
                    y,
                    menuItem =
                        if (menu.bounds.contains(x, y)) ((y - menu.bounds.y) / 48f).toInt()
                        else null,
                    isMenu = true,
                )
            if (!menu.bounds.contains(x, y)) closeMenu()
            return true
        }
        val (p, e) = active() ?: return false
        val handle = handles(p, e).minByOrNull { abs(x - it.x) + abs(y - it.y) } ?: return false
        if (abs(x - handle.x) > 18f || abs(y - handle.y) > 20f || !viewport.contains(x, y))
            return false
        closeMenu()
        press =
            Press(
                id,
                focused,
                x,
                y,
                handle = handle.endpoint,
                offsetX = x - handle.stemX,
                offsetY = y - handle.stemY,
            )
        return true
    }

    fun beginField(id: Int, p: UiPlacement?, x: Float, y: Float) {
        if (p?.node is UiNode.TextField && p.node.enabled) press = Press(id, p.node.key, x, y)
        else press = null
    }

    fun move(x: Float, y: Float): Boolean {
        val current = press ?: return false
        if (current.isMenu) return true
        val p = current.key?.let(placements::get) ?: return false
        val node = p.node as UiNode.TextField
        val e = editor(node)
        if (current.handle != null) {
            val at = offsetAt(p, e, x - current.offsetX, y - current.offsetY)
            if (current.handle == 0) e.select(at, e.caret)
            else if (current.handle == 1) e.select(e.anchor, at) else e.select(at)
            e.handlesVisible = true
            sync()
            return true
        }
        if (current.selected) {
            if (maxOf(abs(x - current.x), abs(y - current.y)) > 1f)
                e.select(e.anchor, offsetAt(p, e, x, y))
            e.handlesVisible = true
            sync()
            return true
        }
        if (
            input?.supportsTouchSelection() != true &&
                maxOf(abs(x - current.x), abs(y - current.y)) > 4f
        ) {
            requestFocus(node.key)
            e.select(offsetAt(p, e, current.x, current.y), offsetAt(p, e, x, y))
            current.selected = true
            sync()
            return true
        }
        return false
    }

    fun cancelPress() {
        press = null
    }

    fun end(x: Float, y: Float): Boolean {
        val current = press ?: return false
        press = null
        if (current.isMenu) {
            val menu = popup
            val index = current.menuItem
            if (
                menu != null &&
                    index != null &&
                    menu.bounds.contains(x, y) &&
                    ((y - menu.bounds.y) / 48f).toInt() == index
            )
                menu.actions.getOrNull(index)?.let(::action)
            return true
        }
        if (current.handle != null || current.selected) {
            showMenu()
            return true
        }
        return false
    }

    fun tap(p: UiPlacement, x: Float, y: Float) {
        val node = p.node as? UiNode.TextField ?: return
        val e = editor(node)
        e.select(offsetAt(p, e, x, y))
        e.handlesVisible = true
        closeMenu()
        sync()
    }

    fun longPress(): Boolean {
        val current = press ?: return false
        if (current.selected || current.isMenu || current.handle != null) return false
        val p = current.key?.let(placements::get) ?: return false
        val node = p.node as UiNode.TextField
        requestFocus(node.key)
        val e = editor(node)
        e.selectWord(offsetAt(p, e, current.x, current.y))
        e.handlesVisible = true
        current.selected = true
        if (!node.readOnly) input?.requestKeyboard()
        sync()
        showMenu()
        return true
    }

    fun advanceLongPress(allow: Boolean) {
        val current = press ?: return
        if (allow && current.at.elapsedNow().inWholeMilliseconds >= 500L) longPress()
    }

    fun contextAt(p: UiPlacement): Boolean {
        requestFocus(p.node.key)
        showMenu()
        return true
    }

    private fun rows(
        node: UiNode.TextField,
        displayed: String,
        width: Float,
    ): List<UiEditableLines.Line> {
        if (node.singleLine) return listOf(UiEditableLines.Line(0, displayed.length))
        val style = theme.typography.body
        val cache = layouts[node.key]
        if (
            cache != null && cache.text == displayed && cache.width == width && cache.style == style
        )
            return cache.rows
        val result = UiEditableLines.wrap(displayed, width.coerceAtLeast(1f), style, measure)
        layouts[node.key] = Lines(displayed, width, style, result)
        return result
    }

    private fun geometry(p: UiPlacement, e: UiTextEditor): Geometry {
        val node = p.node as UiNode.TextField
        val b = p.bounds
        val style = theme.typography.body
        val focused = focused == node.key
        val floating = node.floatingLabel && (focused || node.value.isNotEmpty())
        val y =
            if (node.singleLine)
                b.y + (b.height - style.lineHeight + if (floating) 16f else 0f) / 2f
            else b.y + if (floating) 26f else 12f
        var area =
            UiRect(
                b.x + 12f,
                y,
                (b.width - 24f).coerceAtLeast(0f),
                if (node.singleLine) style.lineHeight else (b.bottom - y - 8f).coerceAtLeast(0f),
            )
        val displayed = node.visualTransformation.filter(e.text)
        val shaped = shaped(node, displayed, area.width, e)
        if(node.singleLine&&shaped!=null) {
            val height=shaped.metrics.height
            area=UiRect(area.x,b.y+(b.height-height+if(floating)16f else 0f)/2f,area.width,height)
        }
        val lines = if (shaped != null) this.shaped.getValue(node.key).rows else rows(node, displayed, area.width)
        if (node.singleLine) {
            val cursor = shaped?.caret(e.caret, e.affinity)?.x ?: prefixWidth(displayed, 0, e.caret)
            if (focused) {
                if (cursor < e.scrollX) e.scrollX = cursor
                else if (cursor > e.scrollX + area.width - 2f) e.scrollX = cursor - area.width + 2f
            }
            e.scrollX =
                e.scrollX.coerceIn(0f, maxOf(0f, (shaped?.metrics?.width ?: measure.width(displayed, style)) - area.width + 2f))
        } else {
            val shape=this.shaped[node.key]
            if(shaped!=null&&shape!=null){
                val caret=shaped.caret(e.caret,e.affinity)
                val current=shape.tops.indexOfLast { it<=caret.y+.01f }.coerceAtLeast(0)
                e.firstLine=e.firstLine.coerceIn(0,shape.tops.lastIndex)
                if(focused){
                    if(current<e.firstLine)e.firstLine=current
                    while(e.firstLine<current && caret.y+caret.height>shape.tops[e.firstLine]+area.height)e.firstLine++
                }
            }else{
                val current=lineAt(lines,e.caret)
                val visible=(area.height/style.lineHeight).toInt().coerceAtLeast(1)
                if(focused){if(current<e.firstLine)e.firstLine=current else if(current>=e.firstLine+visible)e.firstLine=current-visible+1}
                e.firstLine=e.firstLine.coerceIn(0,maxOf(0,lines.size-visible))
            }
        }
        return Geometry(
            area,
            lines,
            displayed,
            if (node.singleLine) 0 else e.firstLine,
            if (node.singleLine) e.scrollX else 0f,
            shaped,
            e.affinity,
            this.shaped[node.key]?.tops ?: lines.indices.map { it*style.lineHeight },
            this.shaped[node.key]?.heights.orEmpty(),
        )
    }

    private fun lineAt(rows: List<UiEditableLines.Line>, index: Int): Int =
        rows.indexOfLast { it.start <= index }.coerceAtLeast(0)

    private fun prefixWidth(value: String, start: Int, end: Int): Float =
        measure.width(
            value.substring(
                start.coerceIn(0, value.length),
                end.coerceIn(start.coerceAtMost(value.length), value.length),
            ),
            theme.typography.body,
        )

    private fun nearest(g: Geometry, line: UiEditableLines.Line, x: Float): Int {
        var best = line.start
        var distance = Float.MAX_VALUE
        var index = line.start
        while (index <= line.end) {
            val d = abs(prefixWidth(g.displayed, line.start, index) - x)
            if (d < distance) {
                distance = d
                best = index
            }
            if (index == line.end) break
            index = UiTextEditor.next(g.displayed, index).coerceAtMost(line.end)
        }
        return best
    }

    private fun offsetAt(p: UiPlacement, e: UiTextEditor, x: Float, y: Float): Int {
        val g = geometry(p, e)
        g.layout?.let { layout ->
            val hit = layout.hit(x - g.area.x + g.scroll, y - g.area.y + g.firstY)
            e.affinity = hit.affinity
            return e.snap(e.text, hit.offset)
        }
        val index =
            (g.first + floor((y - g.area.y) / theme.typography.body.lineHeight).toInt()).coerceIn(
                0,
                g.rows.lastIndex,
            )
        val target = if (rtl) g.area.right - x + g.scroll else x - g.area.x + g.scroll
        return UiTextEditor.boundary(e.text, nearest(g, g.rows[index], target))
    }

    private fun position(g: Geometry, index: Int): Pair<Float, Float> {
        g.layout?.let { layout ->
            val caret = layout.caret(index, g.affinity)
            return (g.area.x + caret.x - g.scroll) to (g.area.y + caret.y - g.firstY)
        }
        val line = lineAt(g.rows, index)
        val width =
            prefixWidth(g.displayed, g.rows[line].start, index.coerceAtMost(g.rows[line].end))
        return (if (rtl) g.area.right - width + g.scroll else g.area.x + width - g.scroll) to
            (g.area.y + (line - g.first) * theme.typography.body.lineHeight)
    }

    private fun handles(p: UiPlacement, e: UiTextEditor): List<Handle> {
        if (!e.handlesVisible || input?.supportsTouchSelection() != true) return emptyList()
        if (viewport.width < 16f || viewport.height < 16f) return emptyList()
        val visible = p.clip.intersect(viewport)
        if (visible.width <= 0f || visible.height <= 0f) return emptyList()
        val g = geometry(p, e)
        fun make(endpoint: Int, offset: Int): Handle? {
            val (x, y) = position(g, offset)
            val bottom = y + (g.layout?.caret(offset,e.affinity)?.height ?: theme.typography.body.lineHeight)
            if (
                x < g.area.x - 1f ||
                    x > g.area.right + 1f ||
                    y < g.area.y - 1f ||
                    bottom > g.area.bottom + 1f ||
                    x < visible.x - 1f ||
                    x > visible.right + 1f ||
                    bottom < visible.y - 1f ||
                    bottom > visible.bottom + 1f
            )
                return null
            val side =
                if (e.selection.collapsed) 0f
                else if ((endpoint == 0) == (e.anchor <= e.caret)) -6f else 6f
            return Handle(
                endpoint,
                (x + side).coerceIn(viewport.x + 8f, viewport.right - 8f),
                (bottom + 8f).coerceIn(viewport.y + 8f, viewport.bottom - 8f),
                x,
                y,
            )
        }
        return if (e.selection.collapsed) listOfNotNull(make(2, e.caret))
        else listOfNotNull(make(0, e.anchor), make(1, e.caret))
    }

    private fun selectionBounds(p: UiPlacement, e: UiTextEditor): UiRect {
        val g = geometry(p, e)
        g.layout?.selection(e.selection.start, e.selection.end)?.takeIf { it.isNotEmpty() }?.let { rectangles ->
            val left = rectangles.minOf { it.x }
            val top = rectangles.minOf { it.y }
            val right = rectangles.maxOf { it.x + it.width }
            val bottom = rectangles.maxOf { it.y + it.height }
            return UiRect(g.area.x + left - g.scroll, g.area.y + top - g.firstY, right - left, bottom - top)
        }
        val (x0, y0) = position(g, e.selection.min)
        val (x1, y1) = position(g, e.selection.max)
        return UiRect(
                if (y0 == y1) minOf(x0, x1) else g.area.x,
                minOf(y0, y1),
                if (y0 == y1) maxOf(2f, abs(x1 - x0)) else g.area.width,
                abs(y1 - y0) + theme.typography.body.lineHeight,
            )
            .intersect(p.clip)
            .intersect(viewport)
    }

    fun draw(canvas: UiCanvas, p: UiPlacement) {
        val node = p.node as UiNode.TextField
        val theme = node.localTheme ?: this.theme
        val e = editor(node)
        val b = p.bounds
        val colors = theme.colors
        val focused = focused == node.key
        val border =
            if (node.isError) colors.error else if (focused) colors.primary else colors.outline
        if (node.outlined) {
            canvas.roundRect(b, theme.shapes.medium, border)
            panel(
                canvas,
                b.inset(if (focused) 2f else 1f),
                (theme.shapes.medium - 1f).coerceAtLeast(0f),
                colors.surfaceContainer,
            )
        }
        val floating = node.floatingLabel && (focused || e.text.isNotEmpty())
        if (floating)
            canvas.text(
                node.label,
                b.x + 12f,
                b.y + 4f,
                theme.typography.caption,
                if (node.isError) colors.error
                else if (focused) colors.primary else colors.onSurfaceVariant,
            )
        val g = geometry(p, e)
        val style = theme.typography.body
        canvas.pushClip(g.area)
        try {
            val hint = node.hint.ifEmpty { if (node.floatingLabel && !floating) node.label else "" }
            if (e.text.isEmpty() && (!floating || hint != node.label))
                canvas.text(
                    hint,
                    if (rtl) g.area.right - measure.width(hint, style) else g.area.x,
                    g.area.y,
                    style,
                    colors.onSurfaceVariant,
                )
            val visible = (g.area.height / style.lineHeight).toInt().coerceAtLeast(1)
            if (g.layout != null) {
                val originX = g.area.x - g.scroll
                val originY = g.area.y - g.firstY
                if (focused && !e.selection.collapsed) for (rect in g.layout.selection(e.selection.start, e.selection.end)) {
                    canvas.roundRect(UiRect(originX + rect.x, originY + rect.y, rect.width, rect.height), 2f,
                        (colors.primary and 0xffffff) or 0x44000000)
                }
                if (e.text.isNotEmpty()) canvas.textLayout(g.layout, originX, originY,
                    if (node.isError) colors.error else if (node.enabled) colors.onSurface else colors.onSurfaceVariant)
                for (inline in g.layout.inlineImages) {
                    val rect=inline.placement.bounds
                    canvas.image(inline.image,UiRect(originX+rect.x,originY+rect.y,rect.width,rect.height),-1)
                }
                val annotated = node.editingValue?.annotatedString
                if (!node.isError && !node.visualTransformation.sensitive && annotated?.text == e.text) {
                    for (span in annotated.spanStyles) span.item.color?.let { color ->
                        for (rect in g.layout.selection(span.start, span.end)) {
                            val clip = UiRect(originX + rect.x, originY + rect.y, rect.width, rect.height).intersect(g.area)
                            if (clip.width > 0 && clip.height > 0) {
                                canvas.pushClip(clip)
                                try { canvas.textLayout(g.layout, originX, originY, color) } finally { canvas.popClip() }
                            }
                        }
                    }
                }
                if (focused) e.composition?.let { range ->
                    for (rect in g.layout.selection(range.start, range.end)) canvas.line(
                        originX + rect.x, originY + rect.y + rect.height - 1f,
                        originX + rect.x + rect.width, originY + rect.y + rect.height - 1f, 1f, colors.primary)
                }
            } else for (index in g.first..minOf(g.rows.lastIndex, g.first + visible - 1)) {
                val line = g.rows[index]
                val y = g.area.y + (index - g.first) * style.lineHeight
                if (focused && !e.selection.collapsed) {
                    val start = maxOf(line.start, e.selection.min)
                    val end = minOf(line.end, e.selection.max)
                    if (end > start) {
                        val left = prefixWidth(g.displayed, line.start, start)
                        val right = prefixWidth(g.displayed, line.start, end)
                        canvas.roundRect(
                            UiRect(
                                if (rtl) g.area.right - right + g.scroll
                                else g.area.x + left - g.scroll,
                                y,
                                right - left,
                                style.lineHeight,
                            ),
                            2f,
                            (colors.primary and 0xffffff) or 0x44000000,
                        )
                    }
                }
                if (focused)
                    e.composition?.let { range ->
                        val start = maxOf(line.start, range.min)
                        val end = minOf(line.end, range.max)
                        if (end > start) {
                            val left = prefixWidth(g.displayed, line.start, start)
                            val right = prefixWidth(g.displayed, line.start, end)
                            val x =
                                if (rtl) g.area.right - right + g.scroll
                                else g.area.x + left - g.scroll
                            canvas.line(
                                x,
                                y + style.lineHeight - 1f,
                                x + right - left,
                                y + style.lineHeight - 1f,
                                1f,
                                if (node.isError) colors.error else colors.primary,
                            )
                        }
                    }
                if (e.text.isNotEmpty()) {
                    val value = g.displayed.substring(line.start, line.end)
                    val x =
                        if (rtl) g.area.right - measure.width(value, style) + g.scroll
                        else g.area.x - g.scroll
                    val color =
                        if (node.isError) colors.error
                        else if (node.enabled) colors.onSurface else colors.onSurfaceVariant
                    val annotated = node.editingValue?.annotatedString
                    val spans =
                        if (!node.visualTransformation.sensitive && annotated?.text == e.text)
                            annotated.spanStyles.filter {
                                it.start < line.end && it.end > line.start
                            }
                        else emptyList()
                    if (spans.isEmpty()) canvas.text(value, x, y, style, color)
                    else {
                        val boundaries =
                            (listOf(line.start, line.end) +
                                    spans.flatMap {
                                        listOf(
                                            it.start.coerceIn(line.start, line.end),
                                            it.end.coerceIn(line.start, line.end),
                                        )
                                    })
                                .distinct()
                                .sorted()
                        for (part in 0 until boundaries.lastIndex) {
                            val start = boundaries[part]
                            val end = boundaries[part + 1]
                            var runStyle = style
                            var runColor = color
                            for (span in spans) if (start >= span.start && end <= span.end) {
                                if (!node.isError) runColor = span.item.color ?: runColor
                                span.item.fontStyle?.let {
                                    runStyle = runStyle.copy(italic = it == FontStyle.Italic)
                                }
                            }
                            canvas.text(
                                g.displayed.substring(start, end),
                                x + prefixWidth(g.displayed, line.start, start),
                                y,
                                runStyle,
                                runColor,
                            )
                        }
                    }
                }
            }
            if (focused && node.enabled) {
                val (x, y) = position(g, e.caret)
                canvas.roundRect(
                    UiRect(x, y, 2f, g.layout?.caret(e.caret,e.affinity)?.height ?: style.lineHeight),
                    1f,
                    if (node.isError) colors.error else colors.primary,
                )
            }
        } finally {
            canvas.popClip()
        }
    }

    fun drawOverlay(canvas: UiCanvas) {
        active()?.let { (p, e) ->
            // Handles float above list/dialog chrome; only their text anchors follow parent clips.
            canvas.pushClip(viewport)
            try {
                for (h in handles(p, e)) {
                    canvas.line(h.stemX, h.stemY, h.stemX, h.y, 2f, theme.colors.primary)
                    canvas.roundRect(UiRect(h.x - 8f, h.y - 8f, 16f, 16f), 8f, theme.colors.primary)
                }
            } finally {
                canvas.popClip()
            }
        }
        popup?.let { menu ->
            panel(canvas, menu.bounds, theme.shapes.small, theme.colors.surfaceContainer)
            canvas.pushClip(menu.bounds)
            try {
                menu.actions.forEachIndexed { i, action ->
                    val style = theme.typography.label
                    canvas.text(
                        input?.actionLabel(action) ?: action.name,
                        menu.bounds.x + 16f,
                        menu.bounds.y + i * 48f + (48f - style.lineHeight) / 2f,
                        style,
                        theme.colors.onSurface,
                    )
                }
            } finally {
                canvas.popClip()
            }
        }
    }
}
