package com.mcal.viewmodel

import com.mcal.di.Module
import com.mcal.di.Scope

/** Owner-thread store: keys are stable account/Nav3 entry IDs, never screen positions. */
class ViewModelStore : AutoCloseable {
    private val values = linkedMapOf<String, ViewModel>()
    private var closed = false
    @Suppress("UNCHECKED_CAST")
    fun <T : ViewModel> getOrCreate(key: String, factory: () -> T): T {
        check(!closed); require(key.isNotBlank())
        return values.getOrPut(key, factory) as T
    }
    fun remove(key: String) { values.remove(key)?.clear() }
    override fun close() {
        if (closed) return
        closed = true
        val owned = values.values.toList(); values.clear()
        var failure: Throwable? = null
        owned.asReversed().forEach { try { it.clear() } catch (e: Throwable) { if (failure == null) failure = e } }
        failure?.let { throw it }
    }
}

/** The existing Native DI container owns scoped models and clears them with the account scope. */
inline fun <reified T : ViewModel> Module.viewModel(noinline definition: Scope.() -> T) = scoped(definition)
inline fun <reified T : ViewModel> Scope.getViewModel(): T = get()
