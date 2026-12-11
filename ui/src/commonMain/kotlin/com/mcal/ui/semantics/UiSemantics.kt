package com.mcal.ui.semantics

import com.mcal.ui.geometry.UiRect

public data class UiSemantics(
    public val key: String,
    public val role: Role,
    public val label: String,
    public val enabled: Boolean,
    public val focused: Boolean,
    public val value: String?,
    public val bounds: UiRect,
    public val readOnly: Boolean = false,
    public val selected: Boolean? = null,
    public val checked: Boolean? = null,
    public val password: Boolean = false,
    public val selection: com.mcal.ui.text.TextRange? = null,
    public val composition: com.mcal.ui.text.TextRange? = null,
    public val range: UiSemanticsRange? = null,
    public val actions: Set<UiAccessibilityAction> = emptySet(),
    public val textGeometry: UiSemanticsTextGeometry? = null,
) {
    public enum class Role {
        Text,
        Dialog,
        Button,
        Tab,
        Switch,
        Slider,
        TextField,
        Checkbox,
        RadioButton,
        Image,
        ScrollView,
    }
}

public data class UiSemanticsRange(public val value: Float, public val minimum: Float, public val maximum: Float, public val step: Float = 0f)

/** Visible, clipped grapheme boxes in logical window coordinates; source offsets are UTF-16. */
public data class UiSemanticsGrapheme(public val start: Int, public val end: Int, public val bounds: UiRect, public val rightToLeft: Boolean)
/** Missing offscreen graphemes intentionally have no coordinate box. */
public data class UiSemanticsTextGeometry(
    public val graphemes: List<UiSemanticsGrapheme>,
    public val available: Boolean = true,
    public val caret: UiRect? = null,
    public val caretOffset: Int = 0,
    public val affinity: com.mcal.text.CaretAffinity = com.mcal.text.CaretAffinity.After,
    public val lines: List<com.mcal.ui.text.TextRange> = emptyList(),
)
