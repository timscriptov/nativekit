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
    public val affinity: com.mcal.text.CaretAffinity? = null,
)
/** Host-owned OS accessibility connection. Close removes nodes and callbacks immediately. */
public interface UiAccessibilityBridge : AutoCloseable {
    public fun update(nodes: List<UiSemantics>, onAction: (UiAccessibilityRequest) -> Boolean)
}

/** Android/JNI hosts exchange the same immutable snapshot used by browser and native adapters. */
public fun List<UiSemantics>.encodeAccessibilitySnapshot(): String {
    require(size<=4096) { "Accessibility node limit exceeded" }
    require(sumOf { it.key.length.toLong()+it.label.length+(if(it.password)0 else it.value?.length ?: 0) }<=262144L) { "Accessibility text snapshot limit exceeded" }
    require(sumOf { it.textGeometry?.graphemes?.size?.toLong() ?: 0L }<=16384L && sumOf { it.textGeometry?.lines?.size?.toLong() ?: 0L }<=8192L) { "Accessibility geometry snapshot limit exceeded" }
    val encoded=buildJsonArray {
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
        node.textGeometry?.takeUnless { node.password }?.let { geometry ->
            put("textGeometry",buildJsonObject {
                put("available",geometry.available)
                put("caretOffset",geometry.caretOffset);put("affinity",geometry.affinity.name)
                put("lines",buildJsonArray { for(line in geometry.lines)add(buildJsonArray { add(JsonPrimitive(line.start));add(JsonPrimitive(line.end)) }) })
                geometry.caret?.let { caret -> put("caret",buildJsonArray {add(JsonPrimitive(caret.x));add(JsonPrimitive(caret.y));add(JsonPrimitive(caret.width));add(JsonPrimitive(caret.height))}) }
                put("graphemes",buildJsonArray { for(grapheme in geometry.graphemes)add(buildJsonArray {
                    add(JsonPrimitive(grapheme.start));add(JsonPrimitive(grapheme.end));add(JsonPrimitive(grapheme.bounds.x));add(JsonPrimitive(grapheme.bounds.y));
                    add(JsonPrimitive(grapheme.bounds.width));add(JsonPrimitive(grapheme.bounds.height));add(JsonPrimitive(grapheme.rightToLeft))
                }) })
            })
        }
        put("actions", JsonArray(node.actions.map { JsonPrimitive(it.name) }))
    })
    }.toString()
    require(encoded.encodeToByteArray().size<=2*1024*1024) { "Accessibility snapshot exceeds its byte limit" }
    return encoded
}
