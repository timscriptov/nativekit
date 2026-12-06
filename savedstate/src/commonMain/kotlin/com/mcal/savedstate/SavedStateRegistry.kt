package com.mcal.savedstate

import kotlinx.serialization.json.*

/** The registry belongs to one navigation entry, window, or account; providers never own resources. */
public class SavedStateRegistry(restored: Map<String, JsonElement> = emptyMap()) {
    private val pending = restored.toMutableMap()
    private val providers = linkedMapOf<String, () -> JsonElement>()

    public fun consume(key: String): JsonElement? = pending.remove(key)
    public fun register(key: String, provider: () -> JsonElement): AutoCloseable {
        require(key.isNotBlank() && key !in providers) { "Duplicate saved-state provider: $key" }
        providers[key] = provider
        return AutoCloseable { if (providers[key] === provider) providers.remove(key) }
    }
    public fun save(): Map<String, JsonElement> = pending.toMutableMap().apply {
        providers.forEach { (key, provider) -> put(key, provider()) }
    }
    public fun encode(): String = JsonObject(save()).toString()

    public companion object {
        public fun decode(value: String, maximumCharacters: Int = 1_048_576): SavedStateRegistry {
            require(value.length <= maximumCharacters) { "Saved state exceeds its size limit" }
            return SavedStateRegistry(Json.parseToJsonElement(value).jsonObject)
        }
    }
}
