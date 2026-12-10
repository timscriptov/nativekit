package com.mcal.navigation

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.*

/** Independent entry sequences. Keep a separate NavigationHost alive for every tab.
 * Adapters set inactive hosts to Created and flush every host's save before saving this object.
 */
public class NavigationTabs private constructor(navigators: Map<String, Navigator>, selected: String, @Suppress("UNUSED_PARAMETER") restored: Unit) {
    public constructor(roots: Map<String, NavKey>, selected: String = roots.keys.first()) :
        this(roots.mapValues { Navigator(it.value) }, selected, Unit)

    public val navigators: Map<String, Navigator> = navigators.toMap()
    private val mutableSelected = MutableStateFlow(selected)
    public val selected: StateFlow<String> = mutableSelected.asStateFlow()
    public val current: Navigator get() = navigators.getValue(selected.value)
    init {
        require(navigators.isNotEmpty() && navigators.keys.all { it.isNotBlank() })
        require(selected in navigators) { "Unknown selected tab" }
    }

    public fun select(tab: String) {
        require(tab in navigators) { "Unknown tab $tab" }
        mutableSelected.value = tab
    }

    public fun saveState(serializer: KSerializer<NavKey>, json: Json = Json): String = JsonObject(mapOf(
        "version" to JsonPrimitive(1),
        "selected" to JsonPrimitive(selected.value),
        "tabs" to JsonObject(navigators.mapValues { (_, navigator) -> json.parseToJsonElement(navigator.saveState(serializer, json)) }),
    )).toString()

    public companion object {
        public fun restoreState(value: String, serializer: KSerializer<NavKey>, json: Json = Json): NavigationTabs {
            val snapshot = json.parseToJsonElement(value).jsonObject
            require(snapshot.getValue("version").jsonPrimitive.int == 1) { "Unsupported tab snapshot version" }
            val navigators = snapshot.getValue("tabs").jsonObject.mapValues { (_, data) -> Navigator.restoreState(data.toString(), serializer, json) }
            return NavigationTabs(navigators, snapshot.getValue("selected").jsonPrimitive.content, Unit)
        }
    }
}
