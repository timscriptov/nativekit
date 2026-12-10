package com.mcal.navigation

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/** Atomic data transitions; hosts run screen callbacks on their injected UI dispatcher. */
public class Navigator private constructor(initial: NavigationState) {
    public constructor(root: NavKey) : this(NavigationState(listOf(NavEntry(1L, root)), 2L))

    private val mutableState = MutableStateFlow(initial)
    public val state: StateFlow<NavigationState> = mutableState.asStateFlow()

    private fun change(transform: (NavigationState) -> NavigationState?): Boolean {
        while (true) {
            val before = state.value
            val after = transform(before) ?: return false
            if (mutableState.compareAndSet(before, after)) return true
        }
    }

    public fun push(route: NavKey): Unit {
        change { before ->
            check(before.nextId < Long.MAX_VALUE)
            before.copy(
                backStack = before.backStack + NavEntry(before.nextId, route),
                nextId = before.nextId + 1,
            )
        }
    }

    public fun pop(): Boolean = change {
        if (it.canGoBack) it.copy(backStack = it.backStack.dropLast(1)) else null
    }

    internal fun popExpected(entryIds: List<Long>): Boolean = change { before ->
        if (before.canGoBack && before.backStack.map { it.id } == entryIds)
            before.copy(backStack = before.backStack.dropLast(1)) else null
    }

    /** The replacement is atomic, including when a deep link supplies several ancestors. */
    internal fun resetStack(routes: List<NavKey>) {
        require(routes.isNotEmpty()) { "Navigation requires a root entry" }
        val snapshot = routes.toList()
        change { before ->
            check(before.nextId <= Long.MAX_VALUE - snapshot.size)
            NavigationState(snapshot.mapIndexed { index, route -> NavEntry(before.nextId + index, route) }, before.nextId + snapshot.size)
        }
    }

    public fun replace(route: NavKey): Unit {
        change { before ->
            check(before.nextId < Long.MAX_VALUE)
            before.copy(
                backStack = before.backStack.dropLast(1) + NavEntry(before.nextId, route),
                nextId = before.nextId + 1,
            )
        }
    }

    public fun reset(root: NavKey): Unit {
        change { before ->
            check(before.nextId < Long.MAX_VALUE)
            NavigationState(listOf(NavEntry(before.nextId, root)), before.nextId + 1)
        }
    }

    public fun popTo(entryId: Long): Boolean = change { before ->
        val index = before.backStack.indexOfFirst { it.id == entryId }
        if (index < 0 || index == before.backStack.lastIndex) null
        else before.copy(backStack = before.backStack.take(index + 1))
    }

    public fun <T> pop(key: ResultKey<T>, value: T): Boolean {
        val result = Json.encodeToJsonElement(key.serializer, value)
        return change { before ->
            if (!before.canGoBack) null
            else {
                val parent = before.backStack[before.backStack.lastIndex - 1]
                before.copy(
                    backStack =
                        before.backStack.dropLast(2) +
                            parent.copy(results = parent.results + (key.name to result)),
                )
            }
        }
    }

    public fun <T> consumeResult(entryId: Long, key: ResultKey<T>): T? {
        while (true) {
            val before = state.value
            val entry = before.backStack.firstOrNull { it.id == entryId } ?: return null
            val encoded = entry.results[key.name] ?: return null
            val result = Json.decodeFromJsonElement(key.serializer, encoded)
            val after =
                before.copy(
                    backStack =
                        before.backStack.map {
                            if (it.id == entryId) it.copy(results = it.results - key.name) else it
                        },
                )
            if (mutableState.compareAndSet(before, after)) return result
        }
    }

    public fun <T> save(entryId: Long, key: String, serializer: KSerializer<T>, value: T): Boolean {
        require(key.isNotBlank())
        val encoded = Json.encodeToJsonElement(serializer, value)
        return change { before ->
            if (before.backStack.none { it.id == entryId }) null
            else
                before.copy(
                    backStack =
                        before.backStack.map {
                            if (it.id == entryId)
                                it.copy(savedState = it.savedState + (key to encoded))
                            else it
                        },
                )
        }
    }

    public fun <T> restore(entryId: Long, key: String, serializer: KSerializer<T>): T? =
        state.value.backStack
            .firstOrNull { it.id == entryId }
            ?.savedState
            ?.get(key)
            ?.let { Json.decodeFromJsonElement(serializer, it) }

    public fun replaceSavedState(entryId: Long, values: Map<String, kotlinx.serialization.json.JsonElement>): Boolean = change { before ->
        if (before.backStack.none { it.id == entryId }) null
        else before.copy(backStack = before.backStack.map { if (it.id == entryId) it.copy(savedState = values.toMap()) else it })
    }

    /**
     * The application supplies a polymorphic/closed route serializer; no live Screen is encoded.
     */
    public fun saveState(serializer: KSerializer<NavKey>, json: Json = Json): String {
        val snapshot = state.value
        return JsonObject(
                mapOf(
                    "version" to JsonPrimitive(1),
                    "nextId" to JsonPrimitive(snapshot.nextId),
                    "entries" to
                        JsonArray(
                            snapshot.backStack.map { entry ->
                                JsonObject(
                                    mapOf(
                                        "id" to JsonPrimitive(entry.id),
                                        "route" to
                                            json.encodeToJsonElement(serializer, entry.route),
                                        "state" to JsonObject(entry.savedState),
                                        "results" to JsonObject(entry.results),
                                    ),
                                )
                            },
                        ),
                ),
            )
            .toString()
    }

    public companion object {
        public fun restoreState(
            value: String,
            serializer: KSerializer<NavKey>,
            json: Json = Json,
        ): Navigator {
            val data = json.parseToJsonElement(value).jsonObject
            require(data.getValue("version").jsonPrimitive.long == 1L) {
                "Unsupported navigation snapshot version"
            }
            val entries =
                data.getValue("entries").jsonArray.map { raw ->
                    val item = raw.jsonObject
                    NavEntry(
                        item.getValue("id").jsonPrimitive.long,
                        json.decodeFromJsonElement(serializer, item.getValue("route")),
                        item.getValue("state").jsonObject.toMap(),
                        item.getValue("results").jsonObject.toMap(),
                    )
                }
            return Navigator(NavigationState(entries, data.getValue("nextId").jsonPrimitive.long))
        }
    }
}
