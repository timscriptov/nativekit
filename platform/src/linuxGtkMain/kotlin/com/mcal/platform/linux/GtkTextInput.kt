@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.linux

import com.mcal.platform.gtk.*
import com.mcal.ui.geometry.UiRect
import com.mcal.ui.input.*
import com.mcal.ui.text.TextRange

/** GtkIMContext owns composition; the shared editor owns the visible text and selection. */
internal class GtkTextInput(private val host: GtkNative) : UiTextInput {
    private data class Paste(val key: String, val epoch: Long, val callback: (String) -> Unit)
    private var key: String? = null
    private var session = 0uL
    private var active = false
    private var readOnly = false
    private var sensitive = false
    private var bounds = UiRect(0f, 0f, 1f, 1f)
    private var snapshot: UiTextEditingState? = null
    private var edit: ((UiTextEdit) -> Unit)? = null
    private var sequence = 0L
    private var nextPaste = 0uL
    private val pastes = mutableMapOf<ULong, Paste>()
    val imeSession: ULong get() = session

    override fun open(key: String, text: String, bounds: UiRect) = open(key, text, bounds, false, false, false)
    override fun open(key: String, text: String, bounds: UiRect, sensitive: Boolean, singleLine: Boolean, readOnly: Boolean) {
        val focusChanged = this.key != key
        if (this.key != key || this.sensitive != sensitive || this.readOnly != readOnly) {
            stop(); this.key = key; this.sensitive = sensitive; this.readOnly = readOnly
            snapshot = null; edit = null; sequence = 0; pastes.clear()
        }
        if (focusChanged) host.checkStatus(nk_gtk_host_focus_renderer(host.pointer))
        this.bounds = bounds; start()
        if (session != 0uL) host.checkStatus(nk_gtk_host_ime_caret(host.pointer, session,
            bounds.x.toDouble(), bounds.y.toDouble(), bounds.width.toDouble(), bounds.height.toDouble()))
    }
    override fun updateEditingState(key: String, state: UiTextEditingState, onSubmit: () -> Unit, onEdit: (UiTextEdit) -> Unit) {
        if (key != this.key) return
        val restart = snapshot != null && snapshot?.epoch != state.epoch
        if (snapshot?.epoch != state.epoch) sequence = 0
        if (state.acknowledgedEdit < sequence) return
        snapshot = state; edit = onEdit
        if (restart) { stop(); start() }
        publishSurrounding()
    }
    private fun start() {
        if (session != 0uL || !active || key == null || readOnly) return
        val purpose = (if (sensitive) NK_GTK_IME_PASSWORD else NK_GTK_IME_TEXT).toInt()
        val hints = if (sensitive) NK_GTK_IME_NO_PREDICTION.toUInt() else 0u
        session = nk_gtk_host_ime_start(host.pointer, purpose, hints)
        check(session != 0uL) { "Cannot start GTK input method" }
        host.checkStatus(nk_gtk_host_ime_caret(host.pointer, session,
            bounds.x.toDouble(), bounds.y.toDouble(), bounds.width.toDouble(), bounds.height.toDouble()))
        publishSurrounding()
    }
    private fun publishSurrounding() {
        val state = snapshot ?: return
        if (session == 0uL) return
        val text = state.text
        fun boundary(index: Int): Int {
            val value = index.coerceIn(0, text.length)
            return if (value > 0 && value < text.length && text[value].isLowSurrogate() && text[value - 1].isHighSurrogate()) value - 1 else value
        }
        val anchor = boundary(state.selection.start); val caret = boundary(state.selection.end)
        val first = minOf(anchor, caret); val last = maxOf(anchor, caret)
        if (last - first > 32768) {
            host.checkStatus(nk_gtk_host_ime_surrounding(host.pointer, session, "", 0u, 0u, 0u))
            return
        }
        val from = boundary((first - 8192).coerceAtLeast(0))
        var to = (last.toLong() + 8192L).coerceAtMost(text.length.toLong()).toInt()
        if (to < text.length && text[to].isLowSurrogate() && to > 0 && text[to - 1].isHighSurrogate()) to++
        val fragment = text.substring(from, to)
        if ('\u0000' in fragment) {
            host.checkStatus(nk_gtk_host_ime_surrounding(host.pointer, session, "", 0u, 0u, 0u))
            return
        }
        val start = text.substring(from, anchor).encodeToByteArray().size
        val end = text.substring(from, caret).encodeToByteArray().size
        host.checkStatus(nk_gtk_host_ime_surrounding(host.pointer, session, fragment, fragment.encodeToByteArray().size.toUInt(),
            start.toUInt(), end.toUInt()))
    }
    private fun stop() {
        if (session != 0uL) { host.checkStatus(nk_gtk_host_ime_stop(host.pointer, session)); session = 0uL }
    }
    fun focus(value: Boolean) { if (active == value) return; active = value; if (active) start() else { stop(); pastes.clear() } }
    fun reset() { if (session != 0uL) host.checkStatus(nk_gtk_host_ime_reset(host.pointer, session)); pastes.clear() }
    override fun canPaste(): Boolean = key != null && !readOnly
    override fun supportsTouchSelection(): Boolean = true
    override fun setClipboard(text: String) {
        host.checkStatus(nk_gtk_host_clipboard_set(host.pointer, text, text.encodeToByteArray().size.toUInt(), 0))
    }
    override fun paste(onText: (String) -> Unit): Boolean {
        val field = key ?: return false; val state = snapshot ?: return false
        check(nextPaste < ULong.MAX_VALUE); val token = ++nextPaste
        pastes[token] = Paste(field, state.epoch, onText)
        try { host.checkStatus(nk_gtk_host_clipboard_request(host.pointer, token, 0)) }
        catch (error: Throwable) { pastes.remove(token); throw error }
        return true
    }
    fun clipboard(event: GtkEvent) {
        val pending = pastes.remove(event.token) ?: return
        if (event.error == 0 && key == pending.key && snapshot?.epoch == pending.epoch) event.text?.let(pending.callback)
    }
    fun delete(event: GtkEvent) {
        if (session == 0uL || event.session != session || event.count < 0 || readOnly) return
        val state = snapshot ?: return
        val cursor = state.selection.end.coerceIn(0, state.text.length)
        val start = shiftCodePointsExact(state.text, cursor, event.offset) ?: return
        val end = shiftCodePointsExact(state.text, start, event.count) ?: return
        if (start > end) return
        val text = state.text.removeRange(start, end)
        check(sequence < Long.MAX_VALUE); sequence++
        val value = UiTextEdit(text, TextRange(start, start), state.epoch, sequence)
        snapshot = state.copy(text = text, selection = value.selection, composition = null)
        edit?.invoke(value)
    }
    override fun close() { stop(); key = null; snapshot = null; edit = null; pastes.clear() }
}

private fun shiftCodePointsExact(text: String, index: Int, amount: Int): Int? {
    val count = if (amount < 0) -amount.toLong() else amount.toLong()
    if (count > text.length) return null
    var at = index
    repeat(count.toInt()) {
        if (amount >= 0) {
            if (at >= text.length) return null
            val first = text[at++]
            if (first.isHighSurrogate() && at < text.length && text[at].isLowSurrogate()) at++
        } else {
            if (at <= 0) return null
            val last = text[--at]
            if (last.isLowSurrogate() && at > 0 && text[at - 1].isHighSurrogate()) at--
        }
    }
    return at
}

internal fun shiftCodePoints(text: String, index: Int, amount: Int): Int {
    var at = index.coerceIn(0, text.length)
    if (amount >= 0) repeat(minOf(amount, text.length)) {
        if (at < text.length) {
            val first = text[at++]
            if (first.isHighSurrogate() && at < text.length && text[at].isLowSurrogate()) at++
        }
    } else repeat(minOf(-(amount.toLong()), text.length.toLong()).toInt()) {
        if (at > 0) {
            val last = text[--at]
            if (last.isLowSurrogate() && at > 0 && text[at - 1].isHighSurrogate()) at--
        }
    }
    return at
}
