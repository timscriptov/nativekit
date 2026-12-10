package com.mcal.image.ui

import com.mcal.assets.*
import com.mcal.image.*
import com.mcal.runtime.AsyncCloseable
import kotlinx.coroutines.delay
import kotlin.time.TimeSource

internal class DecodedUiFrame(bytes:ByteArray,val durationMillis:Int) {
    private var bytes:ByteArray?=bytes
    fun consume():ByteArray=checkNotNull(bytes){"Frame already consumed"}.also{bytes=null}
}
internal interface ImageUiLease:AsyncCloseable {
    val info:ImageInfo
    suspend fun next():DecodedUiFrame?
    suspend fun reset()
}
internal interface ImageUiBackend:AsyncCloseable {
    suspend fun open(source:AssetSource,policy:AssetPolicy):ImageUiLease
}
internal class PoolImageUiBackend(assets:AssetLoader,pool:ImagePool,private val limits:ImageLimits):ImageUiBackend {
    private var assets:AssetLoader?=assets
    private var pool:ImagePool?=pool
    override suspend fun open(source:AssetSource,policy:AssetPolicy):ImageUiLease {
        val encoded=checkNotNull(assets){"Image backend is closed"}.load(source,policy)
        val lease=checkNotNull(pool){"Image backend is closed"}.open(encoded,limits)
        try {
            val info=lease.info;val pixels=info.width.toLong()*info.height*4
            require(info.width in 1..limits.maxDimension && info.height in 1..limits.maxDimension && pixels<=Int.MAX_VALUE && pixels*8+encoded.size<=limits.maxDecodeBytes){"Image exceeds the UI bridge workspace budget"}
            return object:ImageUiLease {
                override val info=lease.info
                override suspend fun next():DecodedUiFrame?=lease.nextFrame()?.let{DecodedUiFrame(it.rgba(),it.durationMillis)}
                override suspend fun reset(){lease.reset()}
                override suspend fun closeAndJoin(){lease.closeAndJoin()}
            }
        }catch(error:Throwable){kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable){try{lease.closeAndJoin()}catch(close:Throwable){if(close!==error)error.addSuppressed(close)}};throw error}
    }
    override suspend fun closeAndJoin(){
        var failure:Throwable?=null
        try{pool?.closeAndJoin();pool=null}catch(error:Throwable){failure=error}
        try{assets?.closeAndJoin();assets=null}catch(error:Throwable){if(failure==null)failure=error else if(failure!==error)failure!!.addSuppressed(error)}
        failure?.let{throw it}
    }
}
internal interface ImageUiClock { fun now():Long; suspend fun frame():Long }
internal class DefaultImageUiClock:ImageUiClock {
    private val origin=TimeSource.Monotonic.markNow()
    override fun now():Long=origin.elapsedNow().inWholeNanoseconds
    override suspend fun frame():Long {delay(16);return now()}
}
