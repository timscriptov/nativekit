package com.mcal.navigation

import kotlinx.serialization.json.JsonElement

/** Identity belongs to an occurrence on the stack, not to route equality. */
public data class NavEntry(
    public val id: Long,
    public val route: NavKey,
    public val savedState: Map<String, JsonElement> = emptyMap(),
    public val results: Map<String, JsonElement> = emptyMap(),
)
