package com.mcal.image

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Internal key keeps native library configuration out of the common application API. */
internal class ImageRuntimeBinding(val libraryPath:String):AbstractCoroutineContextElement(Key) {
    companion object Key:CoroutineContext.Key<ImageRuntimeBinding>
    init {
        require(libraryPath.length in 1..32767 && libraryPath.isNotBlank() && '\u0000' !in libraryPath){"A bounded native image library path is required"}
        try{libraryPath.encodeToByteArray(throwOnInvalidSequence=true)}
        catch(error:CharacterCodingException){throw IllegalArgumentException("Native image library paths must contain valid Unicode",error)}
    }
    override fun toString():String="NativeImageRuntimeBinding"
}

/** A scoped library is authoritative. Never consult a fallback after an explicit selection. */
internal fun imageRuntimeLibraryPath(context:CoroutineContext,configured:()->String?):String? =
    context[ImageRuntimeBinding]?.libraryPath ?: configured()
