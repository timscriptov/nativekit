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
    public val uiState: NavEntryUiState = NavEntryUiState(savedState)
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
    private var nextTransitionId = 1L
    private val transitions = linkedMapOf<Long, NavTransition>()

    /** Removed owners remain renderable here until their last transition completes. */
    public val retainedEntries: List<NavEntryOwner> get() {
        val live = navigator.state.value.backStack.map { it.id }.toSet()
        return owners.values.filter { it.entry.id !in live }
    }

    public val entries: List<NavEntryOwner> get() = navigator.state.value.backStack.mapNotNull { owners[it.id] }
    public fun owner(id: Long): NavEntryOwner = checkNotNull(owners[id]) { "Entry $id has not been attached" }

    /** A single collector per window; lifecycle changes never recreate surviving entries. */
    public fun start(scope: CoroutineScope): Job {
        check(!closed && observer == null) { "Navigation host is already attached or closed" }
        return scope.launch { navigator.state.collect { synchronize() } }.also { observer = it }
    }

    public suspend fun synchronize(): Unit = lock.withLock { synchronizeLocked() }

    private suspend fun synchronizeLocked() {
        check(!closed)
        withContext(NonCancellable) {
            val stack = navigator.state.value.backStack
            val retained = transitions.values.flatMap { it.entryIds }.toSet()
            var failure: Throwable? = null
            for (id in owners.keys.filter { id -> stack.none { it.id == id } && id !in retained }.asReversed()) {
                val old = owners.remove(id) ?: continue
                try { old.destroy() } catch (error: Throwable) {
                    if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error)
                }
            }
            stack.forEach { owners.getOrPut(it.id) { NavEntryOwner(it, hostScope) } }
            val current = stack.last().id
            val displayable = stack.map { it.id }.toSet() + retained
            val activeResumed = resumed?.takeIf { it in displayable } ?: current
            val activeVisible = visible?.intersect(displayable)?.takeIf { it.isNotEmpty() } ?: setOf(current)
            owners.forEach { (id, owner) ->
                val target = when {
                    hostState.ordinal < LifecycleState.Started.ordinal -> hostState
                    id == activeResumed && hostState == LifecycleState.Resumed -> LifecycleState.Resumed
                    id in retained || id in activeVisible -> LifecycleState.Started
                    else -> LifecycleState.Created
                }
                owner.lifecycle.moveTo(target)
            }
            failure?.let { throw it }
        }
    }

    /** Call before changing the stack; complete when rendering ends. At most 32 leases may be active. */
    public suspend fun beginTransition(visibleEntryIds: Set<Long> = setOf(navigator.state.value.current.id)): NavTransition = lock.withLock {
        synchronizeLocked()
        beginTransitionLocked(visibleEntryIds)
    }

    private fun beginTransitionLocked(ids: Set<Long>): NavTransition {
        val live = navigator.state.value.backStack.map { it.id }.toSet()
        require(ids.isNotEmpty() && ids.all { it in live && it in owners }) { "Transitions require live entries from this host" }
        check(transitions.size < 32) { "Complete outstanding transitions before starting more" }
        check(nextTransitionId < Long.MAX_VALUE)
        return NavTransition(this, nextTransitionId++, ids.toSet()).also { transitions[it.id] = it }
    }

    public suspend fun beginPredictiveBack(): PredictiveBack? = lock.withLock {
        synchronizeLocked()
        val stack = navigator.state.value.backStack
        if (stack.size < 2) return@withLock null
        val transition = beginTransitionLocked(stack.takeLast(2).map { it.id }.toSet())
        synchronizeLocked()
        PredictiveBack(this, transition, stack.map { it.id })
    }

    internal suspend fun completeTransition(transition: NavTransition): Unit = withContext(NonCancellable) { lock.withLock {
        if (transition.completed) return@withLock
        check(transitions[transition.id] === transition)
        transitions.remove(transition.id)
        transition.completed = true
        if (!closed) synchronizeLocked()
    } }

    internal suspend fun commitPredictiveBack(back: PredictiveBack): Boolean = lock.withLock {
        back.committed?.let { return@withLock it }
        if (closed || back.transition.completed) {
            back.committed = false
            return@withLock false
        }
        val committed = navigator.popExpected(back.originalStack)
        back.committed = committed
        if (!committed) {
            transitions.remove(back.transition.id)
            back.transition.completed = true
        }
        synchronizeLocked()
        committed
    }

    public suspend fun visibility(state: LifecycleState, visibleEntryIds: Set<Long>? = null, resumedEntryId: Long? = null) {
        require(state != LifecycleState.Initialized && state != LifecycleState.Destroyed) { "Use close to destroy a host" }
        require(resumedEntryId == null || visibleEntryIds == null || resumedEntryId in visibleEntryIds)
        lock.withLock {
            check(!closed)
            val live = navigator.state.value.backStack.map { it.id }.toSet() + transitions.values.flatMap { it.entryIds }
            require(visibleEntryIds == null || visibleEntryIds.all { it in live }) { "Unknown visible entry" }
            require(resumedEntryId == null || resumedEntryId in live) { "Unknown resumed entry" }
            hostState = state; visible = visibleEntryIds?.toSet(); resumed = resumedEntryId
            synchronizeLocked()
        }
    }

    public fun save(serializer: KSerializer<NavKey>, json: Json = Json): String {
        check(!closed)
        owners.forEach { (id, owner) -> navigator.replaceSavedState(id, owner.savedState.save()) }
        return navigator.saveState(serializer, json)
    }

    public suspend fun close(): Unit = withContext(NonCancellable) {
        observer?.cancelAndJoin()
        closeOwners()
    }

    private suspend fun closeOwners(): Unit = lock.withLock {
        if (closed) return@withLock
        closed = true
        transitions.values.forEach { it.completed = true }
        transitions.clear()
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
