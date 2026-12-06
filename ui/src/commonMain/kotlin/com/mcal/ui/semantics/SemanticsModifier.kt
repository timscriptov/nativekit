package com.mcal.ui.semantics

import com.mcal.ui.Modifier

public class SemanticsPropertyReceiver {
    public var contentDescription: String = ""
}

public fun Modifier.semantics(properties: SemanticsPropertyReceiver.() -> Unit): Modifier {
    val value = SemanticsPropertyReceiver().apply(properties)
    return copy(contentDescription = value.contentDescription)
}
