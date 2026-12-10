package com.mcal.navigation

import com.mcal.savedstate.SavedStateRegistry
import kotlinx.serialization.json.*

public data class NavScrollPosition(public val x: Double, public val y: Double) {
    init { require(x.isFinite() && y.isFinite()) }
}

/** Stable widget keys, never platform focus handles. The UI adapter captures/restores these values. */
public class NavEntryUiState internal constructor(registry: SavedStateRegistry) {
    private val restored = registry.consume("navigation:ui")?.jsonObject
    public var focusKey: String? = restored?.get("focus")?.jsonPrimitive?.contentOrNull
        set(value) { require(value == null || value.isNotBlank()); field = value }
    private val scroll = restored?.get("scroll")?.jsonObject?.mapValues { (_, value) ->
        val position = value.jsonArray
        require(position.size == 2)
        NavScrollPosition(position[0].jsonPrimitive.double, position[1].jsonPrimitive.double)
    }?.toMutableMap() ?: linkedMapOf()

    init {
        require(focusKey == null || focusKey!!.isNotBlank())
        registry.register("navigation:ui") {
            JsonObject(mapOf(
                "focus" to (focusKey?.let { JsonPrimitive(it) } ?: JsonNull),
                "scroll" to JsonObject(scroll.mapValues { (_, value) -> JsonArray(listOf(JsonPrimitive(value.x), JsonPrimitive(value.y))) }),
            ))
        }
    }

    public fun scrollPosition(key: String): NavScrollPosition? = scroll[key]
    public fun setScrollPosition(key: String, position: NavScrollPosition) {
        require(key.isNotBlank())
        scroll[key] = position
    }
    public fun removeScrollPosition(key: String) { scroll.remove(key) }
}
