package com.mcal.ui.runtime

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** A portable small-state codec; resources and native handles must never be saved. */
public interface UiSaver<T> {
    public fun save(value: T): JsonElement
    public fun restore(value: JsonElement): T
}

public fun <T> uiSaver(serializer: KSerializer<T>, json: Json = Json): UiSaver<T> = object : UiSaver<T> {
    override fun save(value: T): JsonElement = json.encodeToJsonElement(serializer, value)
    override fun restore(value: JsonElement): T = json.decodeFromJsonElement(serializer, value)
}
