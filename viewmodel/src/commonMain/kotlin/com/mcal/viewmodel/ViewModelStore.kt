package com.mcal.viewmodel

import com.mcal.di.Module
import com.mcal.di.Scope
import com.mcal.di.SuspendCloseable
import kotlin.reflect.KClass

/** Owner-thread store: keys are stable account/Nav3 entry IDs, never screen positions. */
class ViewModelStore : SuspendCloseable {
    private data class Entry(val type: KClass<*>, val model: ViewModel)
    private val values = linkedMapOf<String, Entry>()
    private var clearing: List<ViewModel> = emptyList()
    private var closed = false
    inline fun <reified T : ViewModel> getOrCreate(key: String, noinline factory: () -> T): T = getOrCreate(key, T::class, factory)

    @Suppress("UNCHECKED_CAST")
    fun <T : ViewModel> getOrCreate(key: String, type: KClass<T>, factory: () -> T): T {
        check(!closed); require(key.isNotBlank())
        val entry = values.getOrPut(key) { Entry(type, factory()) }
        require(entry.type == type) { "ViewModel key $key is already owned by ${entry.type.simpleName}" }
        return entry.model as T
    }
    fun remove(key: String) { values.remove(key)?.model?.let { clearing = clearing + it; it.clear() } }
    suspend fun removeAndJoin(key: String) { remove(key); awaitPending() }
    private suspend fun awaitPending() {
        var failure: Throwable? = null
        for (model in clearing) try { model.awaitCleared() } catch (error: Throwable) {
            if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error)
        }
        clearing = emptyList()
        failure?.let { throw it }
    }
    suspend fun clearAndJoin() { close(); awaitPending() }
    override suspend fun closeAndJoin() = clearAndJoin()
    override fun close() {
        if (closed) return
        closed = true
        val owned = values.values.map { it.model }.asReversed(); values.clear()
        clearing = clearing + owned
        var failure: Throwable? = null
        owned.forEach { try { it.clear() } catch (e: Throwable) { if (failure == null) failure = e } }
        failure?.let { throw it }
    }
}

/** The existing Native DI container owns scoped models and clears them with the account scope. */
inline fun <reified T : ViewModel> Module.viewModel(noinline definition: Scope.() -> T) = scoped { definition() }
inline fun <reified T : ViewModel> Scope.getViewModel(): T = get()
