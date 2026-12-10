@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.ios

import com.mcal.ui.geometry.UiRect
import com.mcal.ui.input.*
import com.mcal.ui.text.TextRange
import kotlinx.cinterop.*
import platform.CoreGraphics.CGRectMake
import platform.Foundation.*
import platform.UIKit.*

/** UIKit mirror retains native marked text while the shared scene draws the visible field. */
internal class IOSTextInput(parent: UIView, private val changed: () -> Unit) : UiTextInput {
    private val mirror = UITextView(frame = CGRectMake(0.0, 0.0, 1.0, 1.0))
    private val delegate = TextDelegate(this)
    private var key: String? = null
    private var epoch: Long? = null
    private var sequence = 0L
    private var onEdit: ((UiTextEdit) -> Unit)? = null
    private var onSubmit: (() -> Unit)? = null
    private var mutating = false
    private var closed = false
    private var readOnly = false
    private var singleLine = false
    init {
        mirror.alpha = 0.01; mirror.userInteractionEnabled = false; mirror.accessibilityElementsHidden = true
        mirror.delegate = delegate; parent.addSubview(mirror)
    }
    override fun open(key: String, text: String, bounds: UiRect) = open(key, text, bounds, false, false, false)
    override fun open(key: String, text: String, bounds: UiRect, sensitive: Boolean, singleLine: Boolean, readOnly: Boolean) {
        check(!closed)
        if (this.key != key) {
            this.key = key; epoch = null; sequence = 0; onEdit = null; onSubmit = null
            mutating = true; try { mirror.text = text } finally { mutating = false }
        }
        this.readOnly = readOnly; this.singleLine = singleLine
        mirror.secureTextEntry = sensitive; mirror.editable = !readOnly
        mirror.frame = CGRectMake(bounds.x.toDouble(), bounds.y.toDouble(), 1.0, 1.0)
        if (readOnly) mirror.resignFirstResponder()
    }
    override fun updateEditingState(key: String, state: UiTextEditingState, onSubmit: () -> Unit, onEdit: (UiTextEdit) -> Unit) {
        if (closed || key != this.key) return
        if (epoch != state.epoch) { epoch = state.epoch; sequence = 0 }
        this.onSubmit = onSubmit; this.onEdit = onEdit
        if (state.acknowledgedEdit < sequence) return
        mutating = true
        try {
            if (mirror.text != state.text) mirror.text = state.text
            val start = minOf(state.selection.start, state.selection.end).coerceIn(0, state.text.length)
            val end = maxOf(state.selection.start, state.selection.end).coerceIn(start, state.text.length)
            if (mirror.markedTextRange == null || state.composition == null)
                mirror.selectedRange = NSMakeRange(start.toULong(), (end - start).toULong())
        } finally { mutating = false }
    }
    override fun requestKeyboard() { if (!closed && key != null && !readOnly) mirror.becomeFirstResponder() }
    override fun clipboard(): String? = UIPasteboard.generalPasteboard.string
    override fun setClipboard(text: String) { UIPasteboard.generalPasteboard.string = text }
    override fun close() {
        if (closed) return
        key = null; onEdit = null; onSubmit = null; epoch = null; sequence = 0
        mirror.resignFirstResponder()
    }
    fun dispose() {
        if (closed) return
        close(); closed = true; mirror.delegate = null; mirror.removeFromSuperview()
    }
    fun active(value: Boolean) { if (!value) mirror.resignFirstResponder() }
    fun shouldReplace(text: String): Boolean {
        if (closed || key == null || readOnly) return false
        if (singleLine && text == "\n" && mirror.markedTextRange == null) { onSubmit?.invoke(); changed(); return false }
        return true
    }
    fun publish() {
        if (closed || mutating || readOnly || key == null) return
        val currentEpoch = epoch ?: return
        val value = mirror.text ?: ""
        val selection = mirror.selectedRange.useContents {
            val start = location.toInt().coerceIn(0, value.length)
            TextRange(start, (location + length).toInt().coerceIn(start, value.length))
        }
        val composition = mirror.markedTextRange?.let { marked ->
            val start = mirror.offsetFromPosition(mirror.beginningOfDocument, marked.start).toInt().coerceIn(0, value.length)
            val end = mirror.offsetFromPosition(mirror.beginningOfDocument, marked.end).toInt().coerceIn(start, value.length)
            if (start < end) TextRange(start, end) else null
        }
        check(sequence < Long.MAX_VALUE); sequence++
        onEdit?.invoke(UiTextEdit(value, selection, currentEpoch, sequence, composition)); changed()
    }
}

private class TextDelegate(private val owner: IOSTextInput) : NSObject(), UITextViewDelegateProtocol {
    override fun textViewDidChange(textView: UITextView) { owner.publish() }
    override fun textViewDidChangeSelection(textView: UITextView) { owner.publish() }
    override fun textView(textView: UITextView, shouldChangeTextInRange: CValue<NSRange>, replacementText: String): Boolean =
        owner.shouldReplace(replacementText)
}
