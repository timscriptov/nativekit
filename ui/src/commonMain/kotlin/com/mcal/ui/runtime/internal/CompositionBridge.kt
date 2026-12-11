@file:OptIn(com.mcal.ui.InternalUiApi::class)

package com.mcal.ui.runtime.internal

import com.mcal.ui.InternalUiApi
import com.mcal.ui.UiScope
import com.mcal.ui.runtime.Composable

/** Opaque compiler token; it must leave the same composition and thread in stack order. */
@InternalUiApi
public class CompositionGroupToken internal constructor(
    internal val owner: CompositionThreadState,
    internal val parent: UiScope,
    internal val scope: UiScope,
) {
    internal var closed: Boolean = false
}

internal class CompositionThreadState {
    var scope: UiScope? = null
    val groups = ArrayList<CompositionGroupToken>()
    var readObserver: ((com.mcal.ui.runtime.UiState<*>) -> Unit)? = null
}

internal expect fun compositionThreadState(): CompositionThreadState

/** Host/compiler ABI, separate from the application's composable API. */
@InternalUiApi
public object CompositionBridge {
    internal fun currentScope(): UiScope = checkNotNull(compositionThreadState().scope) {
        "A composable can only run inside an active NativeKit composition. Apply the NativeKit UI compiler plugin."
    }

    /** Qualifies a legacy backend key by the current compiler-owned application call group. */
    public fun scopedKey(localKey: String): String = currentScope().compilerScopedKey(localKey)

    public fun enterCall(callsiteId: Long): CompositionGroupToken {
        val parent = currentScope()
        return enter(parent, parent.compilerCallScope(callsiteId))
    }

    public fun enterKey(callsiteId: Long, keys: Array<out Any?>): CompositionGroupToken {
        val parent = currentScope()
        return enter(parent, parent.compilerKeyScope(callsiteId, keys.toList()))
    }

    private fun enter(parent: UiScope, scope: UiScope): CompositionGroupToken {
        val owner = compositionThreadState()
        val token = CompositionGroupToken(owner, parent, scope)
        owner.groups.add(token)
        owner.scope = scope
        return token
    }

    public fun leave(token: CompositionGroupToken, success: Boolean) {
        val owner = compositionThreadState()
        check(owner === token.owner && !token.closed && owner.groups.lastOrNull() === token && owner.scope === token.scope) {
            "Unbalanced NativeKit composable group or a group used from another thread"
        }
        try {
            token.parent.finishCompilerScope(token.scope, success)
        } finally {
            token.closed = true
            owner.groups.removeAt(owner.groups.lastIndex)
            owner.scope = token.parent
        }
    }

    /** The engine invokes already checked composable content from its private layout callbacks. */
    public fun <T> invokeContent(block: @Composable () -> T): T {
        currentScope()
        return block()
    }

    internal fun <T> withScope(scope: UiScope, block: () -> T): T {
        val owner = compositionThreadState()
        val previous = owner.scope
        val depth = owner.groups.size
        var completed = false
        owner.scope = scope
        try {
            return block().also { completed = true }
        } finally {
            val balanced = owner.groups.size == depth
            while (owner.groups.size > depth) owner.groups.removeAt(owner.groups.lastIndex).closed = true
            owner.scope = previous
            if (completed) check(balanced) { "A NativeKit composable left an open compiler group" }
        }
    }
}

/** Inline compiler intrinsics preserve generic results and Kotlin's non-local return semantics. */
@InternalUiApi
public inline fun <T> callGroup(callsiteId: Long, block: @Composable () -> T): T {
    val token = CompositionBridge.enterCall(callsiteId)
    var success = true
    try { return block() }
    catch (failure: Throwable) { success = false; throw failure }
    finally { CompositionBridge.leave(token, success) }
}

@InternalUiApi
public inline fun <T> keyGroup(callsiteId: Long, keys: Array<out Any?>, block: @Composable () -> T): T {
    val token = CompositionBridge.enterKey(callsiteId, keys)
    var success = true
    try { return block() }
    catch (failure: Throwable) { success = false; throw failure }
    finally { CompositionBridge.leave(token, success) }
}
