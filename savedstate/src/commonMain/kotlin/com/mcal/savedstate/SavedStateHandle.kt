package com.mcal.savedstate

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.*

/** Small UI state only. The host chooses persistence, encryption, and the window/account namespace. */
public class SavedStateHandle(initial: Map<String, JsonElement> = emptyMap(), private val json: Json = Json) {
    private val values = initial.toMutableMap()
    private val observed = mutableMapOf<String, Observed<*>>()
    private class Observed<T>(val serializer: KSerializer<T>, val value: MutableStateFlow<T>) {
        fun update(json: Json, encoded: JsonElement) { value.value = json.decodeFromJsonElement(serializer, encoded) }
    }

    public fun <T> get(key: String, serializer: KSerializer<T>): T? = values[key]?.let { json.decodeFromJsonElement(serializer, it) }

    public fun <T> set(key: String, serializer: KSerializer<T>, value: T) {
        require(key.isNotBlank())
        val encoded = json.encodeToJsonElement(serializer, value)
        observed[key]?.let { observer ->
            require(observer.serializer.descriptor == serializer.descriptor) { "Saved state type changed for $key" }
            observer.update(json, encoded)
        }
        values[key] = encoded
    }

    public fun contains(key: String): Boolean = key in values
    public fun remove(key: String) { values.remove(key); observed.remove(key) }
    public fun snapshot(): Map<String, JsonElement> = values.toMap()

    @Suppress("UNCHECKED_CAST")
    public fun <T> stateFlow(key: String, serializer: KSerializer<T>, initial: T): StateFlow<T> {
        require(key.isNotBlank())
        val old = observed[key]
        if (old != null) {
            require(old.serializer.descriptor == serializer.descriptor) { "Saved state type changed for $key" }
            return (old as Observed<T>).value.asStateFlow()
        }
        val value = if (key in values) json.decodeFromJsonElement(serializer, values.getValue(key)) else initial
        if (key !in values) values[key] = json.encodeToJsonElement(serializer, value)
        return Observed(serializer, MutableStateFlow(value)).also { observed[key] = it }.value.asStateFlow()
    }
}
