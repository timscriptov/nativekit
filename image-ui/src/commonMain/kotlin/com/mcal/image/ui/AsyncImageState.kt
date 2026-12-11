package com.mcal.image.ui

import com.mcal.assets.AssetSource
import com.mcal.assets.AssetPolicy
import com.mcal.ui.widget.UiImage
import org.kotlincrypto.hash.sha2.SHA256

/** Deliberately excludes exception text, URLs, headers and credential/account identifiers. */
public enum class AsyncImageFailure { MissingOwner, Unavailable, CapacityOrDecode, ResetUnsupported }
/** Explicit playback; embedded GIF/APNG/WebP loop metadata is not interpreted. */
public sealed interface ImagePlayback {
    public data object Once:ImagePlayback
    /** Total passes, including the first pass. */
    public data class Repeat(public val count:Int):ImagePlayback { init {require(count in 1..1_000_000)} }
    public data object Forever:ImagePlayback
}
public data class AsyncImageSkeleton(public val radius:Float=8f,public val color:Int?=null,public val highlightColor:Int?=null) {
    init {require(radius.isFinite()&&radius>=0)}
}
internal sealed interface ImageUiUpdate {
    data object Loading:ImageUiUpdate
    class Ready(val image:UiImage):ImageUiUpdate
    class Failed(val failure:AsyncImageFailure):ImageUiUpdate
}
internal class WidgetImageRequest {
    private var source:AssetSource?=null
    private var policy:AssetPolicy?=null
    private var visible=false
    private var animate=false
    private var playback:ImagePlayback=ImagePlayback.Once
    var generation=0L;private set
    private var run=0L
    private var attached=false
    fun select(next:AssetSource,nextPolicy:AssetPolicy,nextVisible:Boolean,nextAnimate:Boolean,nextPlayback:ImagePlayback):Long {
        if(!attached||!sameSource(source,next)||policy!=nextPolicy||visible!=nextVisible||animate!=nextAnimate||playback!=nextPlayback){
            check(generation<Long.MAX_VALUE);generation++;run=0
            source=next;policy=nextPolicy;visible=nextVisible;animate=nextAnimate;playback=nextPlayback;attached=true
        }
        return generation
    }
    fun begin(expected:Long):Long {if(!attached||generation!=expected)return -1;check(run<Long.MAX_VALUE);return ++run}
    fun current(expected:Long,session:Long):Boolean=attached&&generation==expected&&run==session
    fun detach(expected:Long){if(generation==expected){attached=false;source=null;policy=null}}
}
private fun sameSource(previous:AssetSource?,next:AssetSource):Boolean=when {
    previous===next->true
    previous is AssetSource.File&&next is AssetSource.File->previous.path==next.path&&previous.revision==next.revision
    previous is AssetSource.Network&&next is AssetSource.Network->previous.url==next.url&&previous.partition==next.partition&&previous.headers.entries==next.headers.entries
    else->false
}
internal fun privateWidgetKey(key:String):String {
    require(key.length in 1..1024)
    return hashWidgetIdentity(key)
}

/** Compiler-owned paths can grow with ordinary component nesting; hash every UTF-8 byte rather
 * than applying the legacy explicit-key bound or truncating away a distinguishing suffix. */
internal fun hashWidgetIdentity(identity:String):String =
    SHA256().digest(identity.encodeToByteArray(throwOnInvalidSequence=true)).joinToString(""){(it.toInt()and 255).toString(16).padStart(2,'0')}
