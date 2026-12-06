package com.mcal.navigation

import com.mcal.di.Scope
import com.mcal.lifecycle.*
import com.mcal.savedstate.*
import com.mcal.viewmodel.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.*

/** Runtime resources belong to an occurrence on the stack, including equal route values. */
public class NavEntryOwner internal constructor(public val entry: NavEntry, parent: Scope) : LifecycleOwner {
    override val lifecycle: Lifecycle = Lifecycle(LifecycleState.Created)
    public val scope: Scope = parent.containerScope("${parent.id}/entry:${entry.id}", "screen")
    public val savedState: SavedStateRegistry = SavedStateRegistry(entry.savedState)
    @PublishedApi internal val models: ViewModelStore = ViewModelStore()
    private val handles = linkedMapOf<String, SavedStateHandle>()

    public fun state(key: String): SavedStateHandle = handles.getOrPut(key) {
        require(key.isNotBlank())
        val name = "viewmodel:$key"
        SavedStateHandle(savedState.consume(name)?.jsonObject.orEmpty()).also { handle ->
            savedState.register(name) { JsonObject(handle.snapshot()) }
        }
    }

    public inline fun <reified T : ViewModel> viewModel(key: String, noinline factory: () -> T): T = models.getOrCreate(key, factory)

    internal suspend fun destroy() {
        lifecycle.moveTo(LifecycleState.Destroyed)
        var failure: Throwable? = null
        try { models.clearAndJoin() } catch (error: Throwable) { failure = error }
        try { scope.closeAndJoin() } catch (error: Throwable) {
            if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error)
        }
        failure?.let { throw it }
    }
}

/** The host serializes navigation changes on its injected owner dispatcher. */
public class NavigationHost(public val navigator: Navigator, parentScope: Scope, hostId: String) {
    private val hostScope = parentScope.containerScope("${parentScope.id}/host:$hostId", "navigation-host")
    private val owners = linkedMapOf<Long, NavEntryOwner>()
    private val lock = Mutex()
    private var closed = false
    private var hostState = LifecycleState.Resumed
    private var visible: Set<Long>? = null
    private var resumed: Long? = null
    private var observer: Job? = null

    public val entries: List<NavEntryOwner> get() = navigator.state.value.backStack.mapNotNull { owners[it.id] }
    public fun owner(id: Long): NavEntryOwner = checkNotNull(owners[id]) { "Entry $id has not been attached" }

    /** A single collector per window; lifecycle changes never recreate surviving entries. */
    public fun start(scope: CoroutineScope): Job {
        check(!closed && observer == null) { "Navigation host is already attached or closed" }
        return scope.launch { navigator.state.collect { synchronize() } }.also { observer = it }
    }

    public suspend fun synchronize(): Unit = lock.withLock {
        check(!closed)
        withContext(NonCancellable) {
            val stack = navigator.state.value.backStack
            var failure: Throwable? = null
            for (id in owners.keys.filter { id -> stack.none { it.id == id } }.asReversed()) {
                val old = owners.remove(id) ?: continue
                try { old.destroy() } catch (error: Throwable) {
                    if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error)
                }
            }
            stack.forEach { owners.getOrPut(it.id) { NavEntryOwner(it, hostScope) } }
            val current = stack.last().id
            owners.forEach { (id, owner) ->
                val target = when {
                    hostState == LifecycleState.Destroyed -> LifecycleState.Destroyed
                    hostState.ordinal < LifecycleState.Started.ordinal -> hostState
                    id == (resumed ?: current) && hostState == LifecycleState.Resumed -> LifecycleState.Resumed
                    id in (visible ?: setOf(current)) -> LifecycleState.Started
                    else -> LifecycleState.Created
                }
                owner.lifecycle.moveTo(target)
            }
            failure?.let { throw it }
        }
    }

    public suspend fun visibility(state: LifecycleState, visibleEntryIds: Set<Long>? = null, resumedEntryId: Long? = null) {
        require(state != LifecycleState.Initialized && state != LifecycleState.Destroyed) { "Use close to destroy a host" }
        require(resumedEntryId == null || visibleEntryIds == null || resumedEntryId in visibleEntryIds)
        hostState = state; visible = visibleEntryIds; resumed = resumedEntryId
        synchronize()
    }

    public fun save(serializer: KSerializer<NavKey>, json: Json = Json): String {
        check(!closed)
        owners.forEach { (id, owner) -> navigator.replaceSavedState(id, owner.savedState.save()) }
        return navigator.saveState(serializer, json)
    }

    public suspend fun close() {
        observer?.cancelAndJoin()
        closeOwners()
    }

    private suspend fun closeOwners(): Unit = lock.withLock {
        if (closed) return@withLock
        closed = true
        withContext(NonCancellable) {
            var failure: Throwable? = null
            for (owner in owners.values.toList().asReversed()) try { owner.destroy() } catch (error: Throwable) {
                if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error)
            }
            owners.clear()
            try { hostScope.closeAndJoin() } catch (error: Throwable) {
                if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error)
            }
            failure?.let { throw it }
        }
    }
}
