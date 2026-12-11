@file:OptIn(com.mcal.ui.InternalUiApi::class)

package com.mcal.ui.runtime.internal

import kotlin.native.concurrent.ThreadLocal

@ThreadLocal
private var state: CompositionThreadState? = null

internal actual fun compositionThreadState(): CompositionThreadState =
    state ?: CompositionThreadState().also { state = it }
