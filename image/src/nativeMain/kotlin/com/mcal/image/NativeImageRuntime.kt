package com.mcal.image

import kotlin.coroutines.CoroutineContext

@RequiresOptIn("Only SDK native hosts bind native image libraries; common application code uses AsyncImage/ImageSequence")
public annotation class ImageHostApi

/** Per-owner native runtime selection. Add this element to an image pool/owner's parent scope.
 * It overrides environment/default lookup for that scope and its children, never process state.
 * A missing/incompatible selected library fails; it cannot fall back to another loaded runtime.
 * Supply an absolute path for stable file selection, or an intentional platform loader basename.
 * No element preserves existing environment/default behavior (including Apple process Root).
 */
@ImageHostApi
public object NativeImageRuntime {
    public fun context(libraryPath:String):CoroutineContext=ImageRuntimeBinding(libraryPath)
}
