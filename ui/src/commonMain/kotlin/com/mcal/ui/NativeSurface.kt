package com.mcal.ui

import com.mcal.ui.geometry.UiRect

/** A resource whose callbacks detach synchronously and whose finalizers can be joined. */
public interface AsyncCloseable : AutoCloseable {
    public suspend fun closeAndJoin()
}

/** SDK system view. Bounds and clipping use scene logical pixels. Native input remains OS-owned. */
public interface NativeSurface : AsyncCloseable {
    public fun place(bounds: UiRect, clip: UiRect, visible: Boolean, focused: Boolean)
    public fun observeFocus(callback: (Boolean) -> Unit): AutoCloseable
}
