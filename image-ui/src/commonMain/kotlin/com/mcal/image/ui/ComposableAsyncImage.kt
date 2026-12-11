@file:OptIn(com.mcal.ui.InternalUiApi::class)
@file:Suppress("FunctionName")
package com.mcal.image.ui

import com.mcal.assets.AssetPolicy
import com.mcal.assets.AssetSource
import com.mcal.ui.Modifier
import com.mcal.ui.runtime.Composable
import com.mcal.ui.runtime.internal.CompositionBridge
import com.mcal.ui.unit.Dp
import com.mcal.ui.unit.dp
import com.mcal.ui.widget.UiContentScale

/**
 * Loads into the SDK window's image owner. Composition identity is supplied by the compiler's
 * surrounding call group; callers do not allocate backend keys or pass platform adapters.
 * Loading/error slots are ordinary composable functions. Disposal preserves the SDK loader's
 * cancellation, bounded pixel accounting and joined sequence cleanup.
 */
@Composable
public fun AsyncImage(
    source: AssetSource,
    modifier: Modifier = Modifier.size(64.dp),
    contentDescription: String? = null,
    policy: AssetPolicy? = null,
    visible: Boolean = true,
    animate: Boolean = true,
    playback: ImagePlayback = ImagePlayback.Once,
    contentScale: UiContentScale = UiContentScale.Fit,
    cornerRadius: Dp = 0.dp,
    tint: Int = -1,
    skeleton: AsyncImageSkeleton = AsyncImageSkeleton(),
    loading: (@Composable () -> Unit)? = null,
    error: (@Composable (AsyncImageFailure) -> Unit)? = null,
): Unit = CompositionBridge.currentScope().AsyncImage(
    source = source,
    // The full compiler path is unique but may exceed the legacy 1024-character app-key limit.
    key = hashWidgetIdentity(CompositionBridge.scopedKey("image")),
    modifier = modifier,
    contentDescription = contentDescription,
    policy = policy,
    visible = visible,
    animate = animate,
    playback = playback,
    contentScale = contentScale,
    cornerRadius = cornerRadius.value,
    tint = tint,
    skeleton = skeleton,
    loading = loading?.let { slot -> { CompositionBridge.invokeContent(slot) } },
    error = error?.let { slot -> { failure -> CompositionBridge.invokeContent { slot(failure) } } },
)
