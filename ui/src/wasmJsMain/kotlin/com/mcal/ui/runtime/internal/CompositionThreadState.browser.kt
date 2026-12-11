@file:OptIn(com.mcal.ui.InternalUiApi::class)

package com.mcal.ui.runtime.internal

// Every browser/worker module instance owns its composition state.
private val state = CompositionThreadState()

internal actual fun compositionThreadState(): CompositionThreadState = state
