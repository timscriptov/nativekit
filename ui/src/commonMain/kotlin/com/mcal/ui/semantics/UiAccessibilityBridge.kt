package com.mcal.ui.semantics

import com.mcal.ui.text.TextRange
import kotlinx.serialization.json.*

public enum class UiAccessibilityAction { Focus, Activate, SetText, SetSelection, SetValue, Increment, Decrement, ScrollForward, ScrollBackward }
public data class UiAccessibilityRequest(
    public val key: String,
    public val action: UiAccessibilityAction,
    public val text: String? = null,
    public val selection: TextRange? = null,
    public val value: Float? = null,
)
/** Host-owned OS accessibility connection. Close removes nodes and callbacks immediately. */
public interface UiAccessibilityBridge : AutoCloseable {
    public fun update(nodes: List<UiSemantics>, onAction: (UiAccessibilityRequest) -> Boolean)
}

/** Android/JNI hosts exchange the same immutable snapshot used by browser and native adapters. */
public fun List<UiSemantics>.encodeAccessibilitySnapshot(): String = buildJsonArray {
    for (node in this@encodeAccessibilitySnapshot) add(buildJsonObject {
        put("key", node.key); put("role", node.role.name); put("label", node.label)
        put("enabled", node.enabled); put("focused", node.focused); put("readOnly", node.readOnly)
        put("password", node.password)
        node.value?.takeUnless { node.password }?.let { put("value", it) }
        node.selected?.let { put("selected", it) }; node.checked?.let { put("checked", it) }
        put("x", node.bounds.x); put("y", node.bounds.y); put("width", node.bounds.width); put("height", node.bounds.height)
        node.selection?.let { put("anchor", it.start); put("caret", it.end) }
        node.composition?.let { put("compositionStart", it.start); put("compositionEnd", it.end) }
        node.range?.let { put("range", buildJsonObject { put("value", it.value); put("minimum", it.minimum); put("maximum", it.maximum); put("step", it.step) }) }
        put("actions", JsonArray(node.actions.map { JsonPrimitive(it.name) }))
    })
}.toString()
