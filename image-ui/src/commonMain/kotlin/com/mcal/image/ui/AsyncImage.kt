@file:OptIn(com.mcal.ui.InternalUiApi::class)

package com.mcal.image.ui

import com.mcal.assets.*
import com.mcal.ui.Modifier
import com.mcal.ui.UiScope
import com.mcal.ui.InternalUiApi
import com.mcal.ui.widget.UiContentScale
import kotlinx.coroutines.CancellationException

private class WidgetRender(val generation:Long,val update:ImageUiUpdate)
/** Declarative SDK image loading. Network defaults to CacheFirst only with an explicit credential
 * partition; file caching requires a revision. Other sources default to Bypass. One-pass is the
 * default; Repeat/Forever are explicit policies, independent of embedded codec loop metadata.
 * [visible] is the host/app visibility signal for offscreen retained content. Disposal stops work.
 */
@InternalUiApi
public fun UiScope.AsyncImage(
    source:AssetSource,key:String,modifier:Modifier=Modifier.width(64f).height(64f),
    contentDescription:String?=null,policy:AssetPolicy?=null,visible:Boolean=true,animate:Boolean=true,
    playback:ImagePlayback=ImagePlayback.Once,contentScale:UiContentScale=UiContentScale.Fit,
    cornerRadius:Float=0f,tint:Int=-1,skeleton:AsyncImageSkeleton=AsyncImageSkeleton(),
    loading:(UiScope.()->Unit)?=null,error:(UiScope.(AsyncImageFailure)->Unit)?=null,
) {
    require(cornerRadius.isFinite()&&cornerRadius>=0)
    val identity=privateWidgetKey(key)
    val selectedPolicy=policy ?: when(source){is AssetSource.File->if(source.revision!=null)AssetPolicy.CacheFirst else AssetPolicy.Bypass;is AssetSource.Network->if(!source.partition.isNullOrBlank())AssetPolicy.CacheFirst else AssetPolicy.Bypass;is AssetSource.Bytes->AssetPolicy.Bypass}
    // The outer keyed remember also rejects duplicate keys in one declarative scope.
    val request=remember("async-image-request:$identity"){WidgetImageRequest()}.value
    RecomposeScope("async-image:$identity") {
        val generation=request.select(source,selectedPolicy,visible,animate,playback)
        val render=remember("render"){WidgetRender(generation,ImageUiUpdate.Loading)}
        DisposableEffect("attachment",generation){AutoCloseable{request.detach(generation)}}
        if(visible)LaunchedEffect("image",generation) {
            val session=request.begin(generation)
            if(session<0)throw CancellationException("Image attachment is no longer current")
            fun update(value:ImageUiUpdate){if(request.current(generation,session))render.value=WidgetRender(generation,value)}
            val owner=coroutineContext[ImageUiOwner]
            if(owner==null)update(ImageUiUpdate.Failed(AsyncImageFailure.MissingOwner))
            else owner.present(source,selectedPolicy,animate,playback,::update)
        }
        if(!visible){Surface(modifier,color=skeleton.color ?: theme.colors.surfaceContainer,radius=skeleton.radius){};return@RecomposeScope}
        val state=render.value.takeIf{it.generation==generation}?.update ?: ImageUiUpdate.Loading
        when(state){
            is ImageUiUpdate.Ready->Image(state.image,contentDescription,modifier,tint,contentScale,cornerRadius)
            is ImageUiUpdate.Failed->if(error!=null)error(state.failure)else Surface(modifier,color=skeleton.color ?: theme.colors.surfaceContainer,radius=skeleton.radius){}
            ImageUiUpdate.Loading->if(loading!=null)loading()else Skeleton(modifier,skeleton.radius,skeleton.color,skeleton.highlightColor)
        }
    }
}
