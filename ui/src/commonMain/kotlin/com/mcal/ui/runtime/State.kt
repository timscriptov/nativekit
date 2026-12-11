package com.mcal.ui.runtime

import kotlin.reflect.KProperty

/** A value whose reads participate in the current composition. */
public interface State<out T> {
    public val value: T
}

/** Observable state. Assigning an unequal value invalidates its current readers. */
public interface MutableState<T> : State<T> {
    override public var value: T
}

public operator fun <T> State<T>.getValue(thisObj: Any?, property: KProperty<*>): T = value

public operator fun <T> MutableState<T>.setValue(thisObj: Any?, property: KProperty<*>, value: T) {
    this.value = value
}
