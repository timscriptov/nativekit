package com.mcal.ui

import com.mcal.ui.geometry.UiRect
import com.mcal.runtime.AsyncCloseable

/** SDK system view. Bounds and clipping use scene logical pixels. Native input remains OS-owned.
 * [close] detaches callbacks immediately; [closeAndJoin] also waits for owned finalizers.
 */
public interface NativeSurface : kotlin.AutoCloseable, AsyncCloseable {
    public fun place(bounds: UiRect, clip: UiRect, visible: Boolean, focused: Boolean)
    public fun observeFocus(callback: (Boolean) -> Unit): AutoCloseable
}
