package com.mcal.ui.input

import com.mcal.ui.geometry.UiRect

/** Host IME integration; the library never opens an Android or desktop window. */
public interface UiTextInput {
    public fun open(key: String, text: String, bounds: UiRect)

    public fun open(key: String, text: String, bounds: UiRect, sensitive: Boolean) {
        open(key, text, bounds)
    }

    public fun open(
        key: String,
        text: String,
        bounds: UiRect,
        sensitive: Boolean,
        singleLine: Boolean,
    ) {
        open(key, text, bounds, sensitive)
    }

    /** Selectable read-only fields keep a mirror while suppressing editable IME ownership. */
    public fun open(
        key: String,
        text: String,
        bounds: UiRect,
        sensitive: Boolean,
        singleLine: Boolean,
        readOnly: Boolean,
    ) {
        if (readOnly) close() else open(key, text, bounds, sensitive, singleLine)
    }

    /** Explicit completed field tap; preparing/focusing a scene never requests a soft keyboard. */
    public fun requestKeyboard() {}

    public fun supportsTouchSelection(): Boolean = false

    /** Native edits are full snapshots, never synthetic backspaces appended to stale text. */
    public fun updateEditingState(
        key: String,
        state: UiTextEditingState,
        onSubmit: () -> Unit,
        onEdit: (text: String, anchor: Int, caret: Int, epoch: Long, sequence: Long) -> Unit,
    ) {}

    /**
     * Full snapshots are optional for older hosts; their existing five-argument callback remains
     * valid.
     */
    public fun updateEditingState(
        key: String,
        state: UiTextEditingState,
        onSubmit: () -> Unit,
        onEdit: (UiTextEdit) -> Unit,
    ) {
        updateEditingState(key, state, onSubmit) { text, anchor, caret, epoch, sequence ->
            onEdit(UiTextEdit(text, com.mcal.ui.text.TextRange(anchor, caret), epoch, sequence))
        }
    }

    public fun clipboard(): String? = null

    public fun setClipboard(text: String) {
        throw UnsupportedOperationException("Clipboard writing is unavailable")
    }

    public fun canPaste(): Boolean = clipboard()?.isNotEmpty() == true

    /** Browser clipboard permissions complete asynchronously; apply only to the same editing session. */
    public fun paste(onText: (String) -> Unit): Boolean {
        val value = clipboard() ?: return false
        onText(value)
        return true
    }

    /** Cut must retain the selected text when the platform rejects a clipboard write. */
    public fun copyText(text: String, onComplete: (Boolean) -> Unit) {
        onComplete(runCatching { setClipboard(text) }.isSuccess)
    }

    /** True when the host owns the popup; false uses the portable menu. */
    public fun showContextMenu(bounds: UiRect): Boolean = false

    public fun hideContextMenu() {}

    public fun actionLabel(action: UiTextAction): String = action.name

    public fun close()
}
