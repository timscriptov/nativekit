@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.ios

import com.mcal.ui.geometry.UiRect
import com.mcal.ui.input.*
import com.mcal.ui.text.TextRange
import kotlinx.cinterop.*
import platform.CoreGraphics.CGRectMake
import platform.Foundation.*
import platform.UIKit.*
import platform.darwin.NSObject

/** A distinct UIKit mirror per session prevents an old input connection editing a later field. */
internal class IOSTextInput(private val parent: UIView, private val changed: () -> Unit) : UiTextInput {
    private var mirror: UITextView? = null
    private var delegate: TextDelegate? = null
    private var generation = 0L
    private var key: String? = null
    private var epoch: Long? = null
    private var sequence = 0L
    private var onEdit: ((UiTextEdit) -> Unit)? = null
    private var onSubmit: (() -> Unit)? = null
    private var mutating = false
    private var retiring = false
    private var disposed = false
    private var readOnly = false
    private var singleLine = false
    private var sensitive = false
    private var bounds = UiRect(0f, 0f, 1f, 1f)

    override fun open(key: String, text: String, bounds: UiRect) = open(key, text, bounds, false, false, false)
    override fun open(key: String, text: String, bounds: UiRect, sensitive: Boolean, singleLine: Boolean, readOnly: Boolean) {
        check(!disposed)
        if (this.key != key || mirror == null) {
            retire()
            check(generation < Long.MAX_VALUE); generation++
            val view = UITextView(frame = CGRectMake(0.0, 0.0, 1.0, 1.0))
            val listener = TextDelegate(this, generation)
            view.alpha = 0.01; view.userInteractionEnabled = false; view.accessibilityElementsHidden = true
            view.delegate = listener; parent.addSubview(view)
            mirror = view; delegate = listener; this.key = key; epoch = null; sequence = 0
            mutating = true; try { view.text = text } finally { mutating = false }
        }
        this.readOnly = readOnly; this.singleLine = singleLine; this.sensitive = sensitive; this.bounds = bounds
        val view = checkNotNull(mirror)
        view.secureTextEntry = sensitive; view.setEditable(!readOnly)
        view.setFrame(CGRectMake(bounds.x.toDouble(), bounds.y.toDouble(), 1.0, 1.0))
        if (readOnly) view.resignFirstResponder()
    }
    override fun updateEditingState(key: String, state: UiTextEditingState, onSubmit: () -> Unit, onEdit: (UiTextEdit) -> Unit) {
        var view = mirror ?: return
        if (disposed || key != this.key) return
        if (epoch != null && epoch != state.epoch) {
            val wasFirstResponder = view.isFirstResponder()
            retire()
            // A reentrant focus change during composition commit owns the newer session.
            if (this.key != null && this.key != key) return
            open(key, state.text, bounds, sensitive, singleLine, readOnly)
            view = mirror ?: return
            if (wasFirstResponder && !readOnly) view.becomeFirstResponder()
        }
        if (epoch != state.epoch) { epoch = state.epoch; sequence = 0 }
        this.onSubmit = onSubmit; this.onEdit = onEdit
        if (state.acknowledgedEdit < sequence) return
        mutating = true
        try {
            if (view.text != state.text) view.text = state.text
            val start = minOf(state.selection.start, state.selection.end).coerceIn(0, state.text.length)
            val end = maxOf(state.selection.start, state.selection.end).coerceIn(start, state.text.length)
            if (view.markedTextRange == null || state.composition == null)
                view.selectedRange = NSMakeRange(start.toULong(), (end - start).toULong())
        } finally { mutating = false }
    }
    override fun requestKeyboard() { if (!disposed && key != null && !readOnly) mirror?.becomeFirstResponder() }
    override fun supportsTouchSelection(): Boolean = true
    override fun clipboard(): String? = UIPasteboard.generalPasteboard.string
    override fun setClipboard(text: String) { UIPasteboard.generalPasteboard.string = text }
    override fun close() { retire() }
    fun dispose() { if (!disposed) { retire(); disposed = true } }
    fun active(value: Boolean) { if (!value) retire() }

    private fun retire() {
        if (retiring) return
        val view = mirror ?: return
        retiring = true
        try {
            // Finish IME composition while the old session and callbacks are still valid.
            view.unmarkText(); view.resignFirstResponder()
        } finally {
            try { view.delegate = null; view.removeFromSuperview() }
            finally {
                if (mirror === view) {
                    mirror = null; delegate = null; key = null; epoch = null; sequence = 0; onEdit = null; onSubmit = null
                    check(generation < Long.MAX_VALUE); generation++
                }
                retiring = false
            }
        }
    }
    fun shouldReplace(token: Long, text: String): Boolean {
        if (disposed || token != generation || key == null || readOnly) return false
        if (singleLine && text == "\n" && mirror?.markedTextRange == null) { onSubmit?.invoke(); changed(); return false }
        return true
    }
    fun publish(token: Long) {
        val view = mirror ?: return
        if (disposed || token != generation || mutating || readOnly || key == null) return
        val currentEpoch = epoch ?: return
        val value = view.text ?: ""
        val selection = view.selectedRange.useContents {
            val start = location.toInt().coerceIn(0, value.length)
            TextRange(start, (location + length).toInt().coerceIn(start, value.length))
        }
        val composition = view.markedTextRange?.let { marked ->
            val start = view.offsetFromPosition(view.beginningOfDocument, marked.start).toInt().coerceIn(0, value.length)
            val end = view.offsetFromPosition(view.beginningOfDocument, marked.end).toInt().coerceIn(start, value.length)
            if (start < end) TextRange(start, end) else null
        }
        check(sequence < Long.MAX_VALUE); sequence++
        onEdit?.invoke(UiTextEdit(value, selection, currentEpoch, sequence, composition)); changed()
    }
}

private class TextDelegate(private val owner: IOSTextInput, private val token: Long) : NSObject(), UITextViewDelegateProtocol {
    override fun textViewDidChange(textView: UITextView) { try { owner.publish(token) } catch (error: Throwable) { println(error.stackTraceToString()) } }
    override fun textViewDidChangeSelection(textView: UITextView) { try { owner.publish(token) } catch (error: Throwable) { println(error.stackTraceToString()) } }
    @ObjCSignatureOverride
    override fun textView(textView: UITextView, shouldChangeTextInRange: CValue<NSRange>, replacementText: String): Boolean =
        try { owner.shouldReplace(token, replacementText) } catch (error: Throwable) { println(error.stackTraceToString()); false }
}
