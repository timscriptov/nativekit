@file:OptIn(com.mcal.ui.InternalUiApi::class)
@file:Suppress("FunctionName")
package com.mcal.image.ui

import com.mcal.assets.AssetPolicy
import com.mcal.assets.AssetSource
import com.mcal.ui.Modifier
import com.mcal.ui.Image
import com.mcal.ui.Skeleton
import com.mcal.ui.Surface
import com.mcal.ui.RecomposeScope
import com.mcal.ui.runtime.*
import com.mcal.ui.unit.Dp
import com.mcal.ui.unit.dp
import com.mcal.ui.widget.UiContentScale
import kotlinx.coroutines.CancellationException

private class WidgetRender(val generation: Long, val update: ImageUiUpdate)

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
) {
    require(cornerRadius.value.isFinite() && cornerRadius.value >= 0)
    val selectedPolicy = policy ?: when (source) {
        is AssetSource.File -> if (source.revision != null) AssetPolicy.CacheFirst else AssetPolicy.Bypass
        is AssetSource.Network -> if (!source.partition.isNullOrBlank()) AssetPolicy.CacheFirst else AssetPolicy.Bypass
        is AssetSource.Bytes -> AssetPolicy.Bypass
    }
    val request = remember { WidgetImageRequest() }
    RecomposeScope {
    val generation = request.select(source, selectedPolicy, visible, animate, playback)
    val render = remember { mutableStateOf(WidgetRender(generation, ImageUiUpdate.Loading)) }
    DisposableEffect(generation) { onDispose { request.detach(generation) } }
    if (visible) LaunchedEffect(generation) {
        val session = request.begin(generation)
        if (session < 0) throw CancellationException("Image attachment is no longer current")
        fun update(value: ImageUiUpdate) {
            if (request.current(generation, session)) render.value = WidgetRender(generation, value)
        }
        val owner = coroutineContext[ImageUiOwner]
        if (owner == null) update(ImageUiUpdate.Failed(AsyncImageFailure.MissingOwner))
        else owner.presentWhileStarted(source, selectedPolicy, animate, playback, ::update)
    }
    val state = render.value.takeIf { it.generation == generation }?.update ?: ImageUiUpdate.Loading
    if (!visible) {
        if (skeleton.color == null) Surface(modifier, radius = skeleton.radius.dp) {}
        else Surface(modifier, color = skeleton.color, radius = skeleton.radius.dp) {}
    } else when (state) {
        is ImageUiUpdate.Ready -> Image(state.image, contentDescription, modifier,
            tint = tint, contentScale = contentScale, cornerRadius = cornerRadius)
        is ImageUiUpdate.Failed -> if (error != null) error(state.failure)
            else if (skeleton.color == null) Surface(modifier, radius = skeleton.radius.dp) {}
            else Surface(modifier, color = skeleton.color, radius = skeleton.radius.dp) {}
        ImageUiUpdate.Loading -> if (loading != null) loading()
            else Skeleton(modifier, skeleton.radius.dp, skeleton.color, skeleton.highlightColor)
    }
    }
}
