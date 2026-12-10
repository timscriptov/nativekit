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
