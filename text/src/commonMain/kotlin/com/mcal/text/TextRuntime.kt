package com.mcal.text

import kotlinx.coroutines.CancellationException

/**
 * Owns loaded font code. Open asynchronously once, then create engines synchronously on their
 * owner thread (including editor workers). Engines own separate state and survive runtime close.
 * Close prevents further creation. Only compiled code may be cached between browser runtimes.
 */
public abstract class TextRuntime internal constructor() : AutoCloseable {
    public fun create(fonts:List<ByteArray>,locale:String="en"):TextEngine {
        require(locale.encodeToByteArray(throwOnInvalidSequence=true).size<=64) { "Locale is too long" }
        require(fonts.all { it.isNotEmpty() && it.size<=32*1024*1024 } && fonts.sumOf { it.size.toLong() }<=64L*1024*1024) {
            "Invalid font byte count"
        }
        return textOperation { createEngine(fonts,locale) }
    }
    protected abstract fun createEngine(fonts:List<ByteArray>,locale:String):TextEngine
    public companion object {
        public suspend fun open():TextRuntime = textOperation { platformTextRuntime() }
    }
}

internal expect suspend fun platformTextRuntime():TextRuntime
internal inline fun <T> textOperation(block:()->T):T = try { block() }
catch(error:CancellationException){throw error}
catch(error:TextEngineException){throw error}
catch(error:Throwable){throw TextEngineException(-1,error.message ?: "Text operation failed",error)}
