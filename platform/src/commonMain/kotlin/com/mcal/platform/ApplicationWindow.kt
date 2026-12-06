package com.mcal.platform

import com.mcal.input.InputDispatcher
import com.mcal.lifecycle.Lifecycle
import com.mcal.lifecycle.LifecycleOwner
import com.mcal.ui.UiScope
import com.mcal.ui.renderer.UiPixels
import com.mcal.ui.runtime.UiScene
import kotlinx.coroutines.CoroutineScope

/** Application code and its screen belong in commonMain. The SDK owns the native window. */
public interface NativeKitApplication {
    public fun create(window: ApplicationWindow)
    public fun closed() {}
}

/** One activity/window owner, retained while its rendering surface is replaced. */
public class ApplicationWindow internal constructor(
    public val scene: UiScene,
    public val input: InputDispatcher,
    public val scope: CoroutineScope,
    override val lifecycle: Lifecycle,
    private val requestClose: () -> Unit,
) : LifecycleOwner {
    /** Optional dynamic RGBA sources, e.g. a decoded image or camera frame. */
    public var images: (String) -> UiPixels? = { null }
    public var onBack: () -> Boolean = { false }
    /** Runs on the UI owner after the SDK releases its disposable rendering caches. */
    public var onMemoryPressure: () -> Unit = {}
    public fun setContent(content: UiScope.() -> Unit): Unit = scene.setContent(content)
    public fun close(): Unit = requestClose()
}
