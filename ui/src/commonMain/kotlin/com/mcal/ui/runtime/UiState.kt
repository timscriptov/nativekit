package com.mcal.ui.runtime

import kotlin.reflect.KProperty

/** State changes invalidate composition; reads and writes belong to the UI owner's thread. */
public class UiState<T> internal constructor(initial: T, private var invalidate: () -> Unit) {
    internal fun bindInvalidation(value: () -> Unit) {
        invalidate = value
    }

    public var value: T = initial
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    public operator fun getValue(owner: Any?, property: KProperty<*>): T = value

    public operator fun setValue(owner: Any?, property: KProperty<*>, value: T) {
        this.value = value
    }
}

public typealias MutableState<T> = UiState<T>

public fun <T> mutableStateOf(value: T): MutableState<T> = UiState(value) {}
