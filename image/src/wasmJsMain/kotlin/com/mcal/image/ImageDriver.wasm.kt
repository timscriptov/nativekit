@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.image

import kotlinx.coroutines.*
import kotlin.js.*
import org.khronos.webgl.*

private external interface BrowserFrame : JsAny {
    val done: Boolean
    val duration: Int
    val bytes: ArrayBuffer?
}
private external interface BrowserSequence : JsAny {
    val width: Int
    val height: Int
    val animated: Int
    val format: Int
    fun next(): Promise<BrowserFrame>
    fun reset(): Promise<JsAny?>
    fun close(): Promise<JsAny?>
}
private external interface BrowserModule : JsAny {
    fun beginImage(bytes: Int8Array, limits: JsArray<JsNumber>): BrowserOpen
}
private external interface BrowserOpen : JsAny { val promise: Promise<BrowserSequence>; fun cancel() }
private fun importImageModule(path: String): Promise<BrowserModule> = js("""{
    const base=globalThis.document?.baseURI || globalThis.location?.href;
    return import(/* webpackIgnore: true */ new URL(path,base).href);
}""")
private fun limitValues(encoded: Int, decoded: Double, dimension: Int, frames: Int, duration: Int): JsArray<JsNumber> =
    js("[encoded,decoded,dimension,frames,duration]")
private fun supportsReset(sequence: BrowserSequence): Boolean = js("sequence.canReset === true && typeof sequence.reset === 'function'")
private fun asBytes(buffer: ArrayBuffer): Int8Array = js("new Int8Array(buffer)")

private class WasmImageDriver(private val sequence: BrowserSequence, override val info: ImageInfo) : ImageDriver {
    override suspend fun next(): ImageFrame? = withContext(NonCancellable) {
        val result = sequence.next().await()
        if (result.done) null else {
            val bytes = asBytes(checkNotNull(result.bytes)).toByteArray()
            check(bytes.size.toLong() == info.width.toLong() * info.height * 4)
            ImageFrame(bytes, result.duration)
        }
    }
    override suspend fun reset() { if(!supportsReset(sequence))throw ImageResetUnsupportedException();withContext(NonCancellable) { sequence.reset().await() } }
    override suspend fun close() { withContext(NonCancellable) { sequence.close().await() } }
}
internal actual suspend fun openImageDriver(encoded: ByteArray, limits: ImageLimits): ImageDriver {
    val module = importImageModule("nativekit/image/nativekit-image.mjs").await()
    val operation = module.beginImage(encoded.toInt8Array(), limitValues(limits.maxEncodedBytes,
        limits.maxDecodeBytes.toDouble(), limits.maxDimension, limits.maxFrames, limits.maxFrameDurationMillis))
    val sequence = try { operation.promise.await() } catch (error: CancellationException) { operation.cancel(); throw error }
    try {
        val width = sequence.width; val height = sequence.height
        check(width in 1..limits.maxDimension && height in 1..limits.maxDimension && width.toLong() * height * 4 <= Int.MAX_VALUE)
        val format = when (sequence.format) { 1 -> ImageFormat.Png; 2 -> ImageFormat.Jpeg; 3 -> ImageFormat.Gif; 4 -> ImageFormat.WebP; else -> error("Unknown image format") }
        return WasmImageDriver(sequence, ImageInfo(width, height, sequence.animated != 0, format))
    } catch (error: Throwable) {
        withContext(NonCancellable) { try { sequence.close().await() } catch (close: Throwable) { error.addSuppressed(close) } }
        throw error
    }
}
