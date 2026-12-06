package com.mcal.ui.input

import com.mcal.ui.text.TextRange

/**
 * Host mirror: epoch rejects stale edits, acknowledgement preserves IME commits still in flight.
 */
public data class UiTextEditingState

constructor(
    public val text: String,
    public val selection: TextRange,
    public val epoch: Long,
    public val acknowledgedEdit: Long = 0,
    public val readOnly: Boolean = false,
    public val composition: TextRange? = null,
)

public enum class UiTextAction {
    SelectAll,
    Copy,
    Cut,
    Paste,
}

/** One atomic native edit, including UTF-16 composition bounds and acknowledgement identity. */
public data class UiTextEdit(
    public val text: String,
    public val selection: TextRange,
    public val epoch: Long,
    public val sequence: Long,
    public val composition: TextRange? = null,
)
