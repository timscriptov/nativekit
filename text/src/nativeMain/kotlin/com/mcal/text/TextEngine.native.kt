@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.text

import kotlinx.cinterop.toKString
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import platform.posix.getenv

internal actual suspend fun platformTextEngine(fonts:List<ByteArray>,locale:String):TextEngine {
    currentCoroutineContext().ensureActive()
    val engine=NativeTextEngine.open(fonts,locale,getenv("NATIVEKIT_RUNTIME_LIBRARY")?.toKString() ?: getenv("NATIVEKIT_TEXT_LIBRARY")?.toKString())
    try { currentCoroutineContext().ensureActive();return engine }
    catch(error:Throwable){
        try{engine.close()}catch(cleanup:Throwable){if(cleanup!==error)error.addSuppressed(cleanup)}
        throw error
    }
}
