package com.mcal.ui.focus

import com.mcal.ui.Modifier

/** Controls focus participation without disabling pointer/semantic actions. */
public class FocusProperties {
    public var canFocus: Boolean = true
}

public fun Modifier.focusProperties(scope: FocusProperties.() -> Unit): Modifier =
    copy(canFocus = FocusProperties().apply(scope).canFocus)
