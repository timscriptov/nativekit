@file:OptIn(com.mcal.ui.InternalUiApi::class)

package com.mcal.ui.runtime

import com.mcal.ui.runtime.internal.CompositionBridge
import kotlinx.coroutines.CoroutineScope
import kotlin.reflect.typeOf

/** Remembers at the compiler-provided call position; changing a key recalculates the value. */
@Composable
public fun <T> remember(vararg keys: Any?, calculation: () -> T): T =
    CompositionBridge.currentScope().compilerRemember(keys.toList(), calculation)

@Composable
public inline fun <reified T> rememberSaveable(
    key: String,
    saver: UiSaver<T>,
    noinline initial: () -> T,
): MutableState<T> = rememberSaveableState(key, typeOf<T>(), saver, initial)

@PublishedApi
internal fun <T> rememberSaveableState(
    key: String,
    type: kotlin.reflect.KType,
    saver: UiSaver<T>,
    initial: () -> T,
): MutableState<T> {
    require(key.isNotBlank()) { "Saved state key must not be blank" }
    return CompositionBridge.currentScope().rememberSaveableTyped(key, type, saver, initial)
}

/** Keeps a value current for a long-lived effect without restarting that effect. */
@Composable
public fun <T> rememberUpdatedState(newValue: T): State<T> {
    val state = remember { mutableStateOf(newValue) }
    state.value = newValue
    return state
}

public interface DisposableEffectResult {
    public fun dispose()
}

public class DisposableEffectScope internal constructor() {
    public fun onDispose(block: () -> Unit): DisposableEffectResult = object : DisposableEffectResult {
        override fun dispose() { block() }
    }
}

/** Starts on commit and disposes when its keys change, its group leaves, or the owner closes. */
@Composable
public fun DisposableEffect(vararg keys: Any?, effect: DisposableEffectScope.() -> DisposableEffectResult) {
    require(keys.isNotEmpty()) { "DisposableEffect requires at least one key" }
    CompositionBridge.currentScope().compilerEffect(keys.toList()) {
        val result = DisposableEffectScope().effect()
        AutoCloseable { result.dispose() }
    }
}

/** A composition-owned coroutine, cancelled and joined by the existing scene/owner lifecycle. */
@Composable
public fun LaunchedEffect(vararg keys: Any?, block: suspend CoroutineScope.() -> Unit) {
    require(keys.isNotEmpty()) { "LaunchedEffect requires at least one key" }
    CompositionBridge.currentScope().compilerLaunch(keys.toList(), block)
}

/** Runs only after a successful composition is committed. */
@Composable
public fun SideEffect(effect: () -> Unit) {
    CompositionBridge.currentScope().compilerEffect(listOf(Any())) {
        effect()
        AutoCloseable { }
    }
}

/** The compiler replaces this intrinsic with a movable group before Kotlin inlining. */
@Composable
public inline fun <T> key(vararg keys: Any?, block: @Composable () -> T): T =
    error("key requires the NativeKit UI compiler plugin")
