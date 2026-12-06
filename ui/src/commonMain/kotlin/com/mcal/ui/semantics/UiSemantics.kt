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
    }
}
