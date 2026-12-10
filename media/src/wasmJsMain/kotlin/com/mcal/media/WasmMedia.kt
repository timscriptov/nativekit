@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.media

import com.mcal.io.BrowserFiles
import com.mcal.io.RandomAccessSource
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.khronos.webgl.*
import org.w3c.files.Blob
import kotlin.coroutines.CoroutineContext
import kotlin.js.*

private external interface MediaReply : JsAny {
    val kind: String
    val message: String
    val handle: Int
    val info: String
    val pcm: Float32Array
    val frames: Int
    val firstFrame: String
    val nanos: String
    val end: Boolean
    val actual: String
    val rgba: Uint8Array
    val duration: String
}
private external interface MediaSourceProvider : JsAny { fun read(position: Double, length: Int): Promise<Int8Array> }
private external interface MediaBridge : JsAny {
    fun openBlob(blob: Blob, options: String): Promise<MediaReply>
    fun openSource(size: Double, provider: MediaSourceProvider, options: String): Promise<MediaReply>
    fun openVideoBlob(blob: Blob, options: String, preference: String, maximum: Int): Promise<MediaReply>
    fun openVideoSource(size: Double, provider: MediaSourceProvider, options: String, preference: String, maximum: Int): Promise<MediaReply>
    fun read(handle: Int, frames: Int): Promise<MediaReply>
    fun seek(handle: Int, frame: String): Promise<MediaReply>
    fun readVideo(handle: Int): Promise<MediaReply>
    fun seekVideo(handle: Int, nanos: String): Promise<MediaReply>
    fun stop(handle: Int)
    fun closeDecoder(handle: Int): Promise<MediaReply>
    fun close(): Promise<MediaReply>
}
private external interface MediaModule : JsAny { fun openMediaFactory(): Promise<MediaBridge> }
private fun importMedia(): Promise<MediaModule> = js("import(/* webpackIgnore: true */ new URL('nativekit/media/nativekit-media.mjs', globalThis.document?.baseURI || globalThis.location.href).href)")
private fun provider(read: (Double, Int) -> Promise<Int8Array>): MediaSourceProvider = js("({read})")
private fun sourceError(kind: String, message: String): JsAny = js("Object.assign(new Error(message), {kind})")
private fun checkReply(reply: MediaReply, source: WasmMediaSource? = null) {
    if (reply.kind.isEmpty()) return
    source?.failure?.let { throw it }
    throw MediaException(MediaFailure.entries.firstOrNull { it.name == reply.kind } ?: MediaFailure.Internal, reply.message.take(4096))
}
// Reusing the worker workspace or disposing a source is unsafe until the imported read
// has settled. Its Kotlin read job still inherits the original cancellable operation.
private suspend fun reply(pending: Promise<MediaReply>): MediaReply = withContext(NonCancellable) { pending.await() }
private fun position(value: String): Long = value.toLongOrNull()?.takeIf { it >= 0 }
    ?: throw MediaException(MediaFailure.Limit, "Media position exceeds signed 64-bit time")

private class WasmMediaSource(inputSource: RandomAccessSource, val size: Long, initialContext: CoroutineContext) {
    private var source: RandomAccessSource? = inputSource
    var context: CoroutineContext = initialContext
    var failure: Throwable? = null
    fun release() { source = null; context = kotlin.coroutines.EmptyCoroutineContext; failure = null }
    @OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
    val provider = provider { at, length ->
        Promise { resolve, reject ->
            CoroutineScope(context).launch(start = CoroutineStart.ATOMIC) {
                try {
                    currentCoroutineContext().ensureActive()
                    require(at.isFinite() && at >= 0 && at <= 9007199254740991.0 && at == at.toLong().toDouble() && length in 1..65536)
                    val start = at.toLong(); require(start <= size && length.toLong() <= size - start)
                    val input = source ?: throw mediaClosed()
                    val bytes = ByteArray(length); var done = 0
                    while (done < length) {
                        currentCoroutineContext().ensureActive()
                        val count = input.readAt(start + done, bytes, done, length - done)
                        if (count == -1) throw MediaException(MediaFailure.Decode, "Media source was truncated")
                        check(count in 1..length-done) { "Invalid media source read count" }
                        done += count
                    }
                    currentCoroutineContext().ensureActive()
                    resolve(bytes.toInt8Array())
                } catch (error: Throwable) {
                    val cause = mediaSourceError(error); failure = cause
                    reject(sourceError((cause as? MediaException)?.kind?.name ?: "Cancelled", cause.message ?: "Media source failed"))
                }
            }
        }
    }
}
private class WasmMediaFactory(private val bridge: MediaBridge) : MediaFactory {
    override val bufferBytes = 4 * 1024 * 1024
    override suspend fun openAudio(source: RandomAccessSource, options: MediaDecodeOptions): MediaDecoderDriver {
        val size = mediaSourceSize(source)
        if (size < 0 || size > 9007199254740991L) throw MediaException(MediaFailure.Limit, "Media source exceeds exact browser file range")
        if (size > options.maximumSourceBytes) throw MediaException(MediaFailure.Limit, "Encoded media exceeds source limit")
        val blob = BrowserFiles.snapshotBlob(source)
        val input = if (blob == null) WasmMediaSource(source, size, currentCoroutineContext()) else null
        var handle = 0
        try {
            val value = reply(if (blob != null) bridge.openBlob(blob, options.json()) else bridge.openSource(size.toDouble(), checkNotNull(input).provider, options.json()))
            if (value.kind.isEmpty()) handle = value.handle
            checkReply(value, input); check(handle > 0) { "Invalid media decoder handle" }
            currentCoroutineContext().ensureActive()
            return WasmMediaDecoder(bridge, handle, mediaInfo(value.info, options), input)
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                try { if (handle > 0) checkReply(reply(bridge.closeDecoder(handle))) }
                catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
                finally { input?.release() }
            }
            throw error
        }
    }
    override suspend fun closeAndJoin() { checkReply(reply(bridge.close())) }
    override suspend fun openVideo(source: RandomAccessSource, options: MediaVideoDecodeOptions): MediaVideoDecoderDriver {
        val size=mediaSourceSize(source)
        if(size<0 || size>9007199254740991L || size>options.maximumSourceBytes)throw MediaException(MediaFailure.Limit,"Video source exceeds exact browser range")
        val blob=BrowserFiles.snapshotBlob(source)
        val input=if(blob==null)WasmMediaSource(source,size,currentCoroutineContext())else null
        var handle=0
        try {
            val value=reply(if(blob!=null)bridge.openVideoBlob(blob,options.json(),options.hardwarePreference.name,options.maximumBufferedFrames)else bridge.openVideoSource(size.toDouble(),checkNotNull(input).provider,options.json(),options.hardwarePreference.name,options.maximumBufferedFrames))
            if(value.kind.isEmpty())handle=value.handle
            checkReply(value,input);check(handle>0){"Invalid video decoder handle"};currentCoroutineContext().ensureActive()
            return WasmMediaVideoDecoder(bridge,handle,mediaVideoInfo(value.info,options,"WebCodecs"),input)
        } catch(error:Throwable) {
            withContext(NonCancellable){
                try {if(handle>0)checkReply(reply(bridge.closeDecoder(handle)))}
                catch(close:Throwable){if(close!==error)error.addSuppressed(close)}finally{input?.release()}
            }
            throw error
        }
    }
}
private class WasmMediaVideoDecoder(private val bridge:MediaBridge,private var handle:Int,override val info:MediaVideoInfo,private var source:WasmMediaSource?):MediaVideoDecoderDriver {
    private val closeGate=Mutex()
    private fun id():Int=handle.takeIf{it>0}?:throw mediaClosed()
    private suspend fun prepare(){source?.let{it.context=currentCoroutineContext();it.failure=null}}
    override fun stop(){if(handle>0)bridge.stop(handle)}
    override suspend fun read(destination:ByteArray,offsetBytes:Int):MediaVideoRead {
        prepare();val value=reply(bridge.readVideo(id()));checkReply(value,source)
        check(value.rgba.length==0 && value.end || value.rgba.length==info.frameBytes){"Invalid RGBA frame response"}
        repeat(value.rgba.length){destination[offsetBytes+it]=value.rgba[it].toByte()}
        return MediaVideoRead(value.rgba.length,value.nanos.toLongOrNull()?:throw MediaException(MediaFailure.Limit,"Video timestamp exceeds signed time"),position(value.duration),value.end)
    }
    override suspend fun seek(timestampNanos:Long):Long {
        prepare();val value=reply(bridge.seekVideo(id(),timestampNanos.toString()));checkReply(value,source);return position(value.actual)
    }
    override suspend fun closeAndJoin()=withContext(NonCancellable){closeGate.withLock{
        if(handle>0){val value=reply(bridge.closeDecoder(handle));if(value.kind!="Closed")checkReply(value);handle=0;source?.release();source=null}
    }}
}
private class WasmMediaDecoder(
    private val bridge: MediaBridge, private var handle: Int, override val info: MediaAudioInfo, private var source: WasmMediaSource?,
) : MediaDecoderDriver {
    private val closeGate = Mutex()
    private fun id(): Int = handle.takeIf { it > 0 } ?: throw mediaClosed()
    private suspend fun prepare() { source?.let { it.context = currentCoroutineContext(); it.failure = null } }
    override fun stop() { if (handle > 0) bridge.stop(handle) }
    override suspend fun read(destination: FloatArray, offsetFrames: Int, frames: Int): MediaAudioRead {
        prepare(); val value = reply(bridge.read(id(), frames)); checkReply(value, source)
        check(value.frames in 0..frames && value.pcm.length == value.frames * info.format.channels) { "Invalid media PCM response" }
        val offset = offsetFrames * info.format.channels
        repeat(value.pcm.length) { index ->
            val sample = value.pcm[index]; check(sample.isFinite() && sample in -1f..1f) { "Invalid normalized media sample" }
            destination[offset + index] = sample
        }
        return MediaAudioRead(value.frames, position(value.firstFrame), position(value.nanos), value.end)
    }
    override suspend fun seek(frame: Long): Long {
        prepare(); val value = reply(bridge.seek(id(), frame.toString())); checkReply(value, source); return position(value.actual)
    }
    override suspend fun closeAndJoin() = withContext(NonCancellable) {
        closeGate.withLock {
            if (handle > 0) {
                val value = reply(bridge.closeDecoder(handle))
                // A terminated worker has already released its entire Wasm instance.
                if (value.kind != "Closed") checkReply(value)
                handle = 0; source?.release(); source = null
            }
        }
    }
}
internal actual suspend fun platformMediaFactory(): MediaFactory {
    val module = importMedia().await()
    val bridge = withContext(NonCancellable) { module.openMediaFactory().await() }
    try { currentCoroutineContext().ensureActive(); return WasmMediaFactory(bridge) }
    catch (error: Throwable) {
        withContext(NonCancellable) { try { checkReply(reply(bridge.close())) } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) } }
        throw error
    }
}
