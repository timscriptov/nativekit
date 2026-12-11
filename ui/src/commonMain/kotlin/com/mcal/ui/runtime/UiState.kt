@file:OptIn(com.mcal.ui.InternalUiApi::class)

package com.mcal.ui.runtime

import kotlin.reflect.KProperty

/** Reads subscribe the current composition or drawing phase; access belongs to the host UI thread. */
@com.mcal.ui.InternalUiApi
public class UiState<T> internal constructor(initial: T, private var invalidate: () -> Unit) : MutableState<T> {
    internal fun bindInvalidation(value: () -> Unit) {
        invalidate = value
    }

    private val observers = LinkedHashSet<() -> Unit>()

    internal fun observe(callback: () -> Unit): () -> Unit {
        observers.add(callback)
        return { observers.remove(callback); Unit }
    }

    override public var value: T = initial
        get() { UiStateReads.record(this); return field }
        set(value) {
            if (field != value) {
                field = value
                invalidate()
                observers.toList().forEach { it() }
            }
        }

    public operator fun getValue(owner: Any?, property: KProperty<*>): T = value

    public operator fun setValue(owner: Any?, property: KProperty<*>, value: T) {
        this.value = value
    }
}

public fun <T> mutableStateOf(value: T): MutableState<T> = UiState(value) {}

/** Reads are scoped to the current UI owner call; nested scenes restore their caller. */
internal object UiStateReads {
    private var current: ((UiState<*>) -> Unit)?
        get() = com.mcal.ui.runtime.internal.compositionThreadState().readObserver
        set(value) { com.mcal.ui.runtime.internal.compositionThreadState().readObserver = value }
    fun record(state: UiState<*>) { current?.invoke(state) }
    fun <T> observe(observer: (UiState<*>) -> Unit, block: () -> T): T {
        val previous = current
        current = observer
        return try { block() } finally { current = previous }
    }
}

internal class UiReadObserver(private val invalidate: () -> Unit) {
    private val subscriptions = LinkedHashMap<UiState<*>, () -> Unit>()
    fun <T> observe(block: () -> T): T {
        val reads = LinkedHashSet<UiState<*>>()
        return try { UiStateReads.observe({ state ->
            reads.add(state)
            if (state !in subscriptions) subscriptions[state] = state.observe(invalidate)
        }, block) } finally {
            subscriptions.keys.filter { it !in reads }.forEach { subscriptions.remove(it)?.invoke() }
        }
    }
    fun close() { subscriptions.values.toList().forEach { it() }; subscriptions.clear() }
}
