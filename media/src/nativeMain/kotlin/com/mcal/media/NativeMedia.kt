@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.media

import com.mcal.io.RandomAccessSource
import kotlinx.atomicfu.atomic
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import platform.posix.memcpy

private class MediaSourceBridge(val source: RandomAccessSource, var context: CoroutineContext) {
    val bytes = ByteArray(65536)
    var failure: Throwable? = null
}
private fun readMediaSource(context: COpaquePointer?, position: ULong, destination: CPointer<ByteVar>?, length: ULong): Long {
    val source = checkNotNull(context).asStableRef<MediaSourceBridge>().get()
    return try {
        require(position <= Long.MAX_VALUE.toULong() && length in 1uL..65536uL)
        val count = runBlocking(source.context) { currentCoroutineContext().ensureActive(); source.source.readAt(position.toLong(), source.bytes, 0, length.toInt()) }
        check(count == -1 || count in 1..length.toInt()) { "Invalid media source read count" }
        if (count < 0) 0 else { source.bytes.usePinned { memcpy(destination, it.addressOf(0), count.convert()) }; count.toLong() }
    } catch (error: Throwable) { source.failure = mediaSourceError(error); -1 }
}
private class MediaApi(val library: MediaLibrary) {
    val open = library.symbol("nk_media_decoder_open").reinterpret<CFunction<(COpaquePointer, CPointer<ByteVar>, ULong, CPointer<ULongVar>) -> Long>>()
    val info = library.symbol("nk_media_decoder_info_json").reinterpret<CFunction<(ULong, CPointer<ByteVar>?, ULong) -> Long>>()
    val read = library.symbol("nk_media_decoder_read").reinterpret<CFunction<(ULong, CPointer<FloatVar>?, ULong, CPointer<ULongVar>) -> Long>>()
    val seek = library.symbol("nk_media_decoder_seek").reinterpret<CFunction<(ULong, ULong, CPointer<ULongVar>) -> Long>>()
    val stop = library.symbol("nk_media_decoder_stop").reinterpret<CFunction<(ULong) -> Long>>()
    val destroy = library.symbol("nk_media_decoder_destroy").reinterpret<CFunction<(ULong) -> Long>>()
    private val error = library.symbol("nk_media_error_copy_json").reinterpret<CFunction<(CPointer<ByteVar>?, ULong) -> Long>>()
    fun check(status: Long, source: MediaSourceBridge? = null) {
        if (status >= 0) return
        source?.failure?.let { throw it }
        val length = error(null, 0uL)
        if (length !in 1..16384) throw MediaException(MediaFailure.Internal, "Invalid media error length")
        val bytes = ByteArray(length.toInt())
        bytes.usePinned { if (error(it.addressOf(0), length.toULong()) != length) throw MediaException(MediaFailure.Internal, "Media error changed during copy") }
        throw mediaError(bytes.decodeToString(throwOnInvalidSequence = true))
    }
    fun info(id: ULong, options: MediaDecodeOptions): MediaAudioInfo {
        val size = info(id, null, 0uL); check(size)
        if (size !in 1..8192) throw MediaException(MediaFailure.Internal, "Invalid media info length")
        val bytes = ByteArray(size.toInt()); bytes.usePinned { check(info(id, it.addressOf(0), size.toULong())) }
        return mediaInfo(bytes.decodeToString(throwOnInvalidSequence = true), options)
    }
}
private class NativeMediaFactory(private val api: MediaApi) : MediaFactory {
    override val bufferBytes = 0
    override suspend fun openVideo(source: RandomAccessSource, options: MediaVideoDecodeOptions): MediaVideoDecoderDriver {
        val result = atomic<NativeMediaVideoDecoder?>(null)
        try {
            val driver = withContext(Dispatchers.IO) {
                val video = try { NativeVideoApi(api) } catch (error: MediaException) {
                    throw MediaException(MediaFailure.Unsupported, "Installed native driver has no video frame backend", error)
                }
                val size = mediaSourceSize(source)
                if (size < 0) throw MediaException(MediaFailure.Io, "Video source has a negative size")
                if (size > options.maximumSourceBytes) throw MediaException(MediaFailure.Limit, "Video source exceeds its size limit")
                val bridge = MediaSourceBridge(source, currentCoroutineContext().minusKey(ContinuationInterceptor))
                val reference = StableRef.create(bridge); var handle = 0uL
                try {
                    memScoped {
                        val descriptor = allocArray<ULongVar>(3); descriptor[0] = size.toULong()
                        val pointers = descriptor.reinterpret<COpaquePointerVar>()
                        pointers[1] = reference.asCPointer(); pointers[2] = staticCFunction(::readMediaSource).reinterpret()
                        val id = alloc<ULongVar>(); id.value = 0uL
                        val json = options.nativeVideoJson().encodeToByteArray()
                        val status = json.usePinned { video.open(descriptor, it.addressOf(0), json.size.toULong(), id.ptr) }
                        handle = id.value; api.check(status, bridge); check(handle != 0uL)
                    }
                    NativeMediaVideoDecoder(api, video, handle, reference, video.info(handle, options)).also { result.value = it }
                } catch (error: Throwable) {
                    try { if (handle != 0uL) api.check(video.destroy(handle)) }
                    catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
                    reference.dispose(); throw error
                }
            }
            currentCoroutineContext().ensureActive(); result.value = null; return driver
        } catch (error: Throwable) {
            withContext(NonCancellable) { try { result.getAndSet(null)?.closeAndJoin() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) } }
            throw error
        }
    }
    override suspend fun openAudio(source: RandomAccessSource, options: MediaDecodeOptions): MediaDecoderDriver {
        val result = atomic<NativeMediaDecoder?>(null)
        try {
            val driver = withContext(Dispatchers.IO) {
                val size = mediaSourceSize(source)
                if (size < 0) throw MediaException(MediaFailure.Io, "Media source has a negative size")
                if (size > options.maximumSourceBytes) throw MediaException(MediaFailure.Limit, "Encoded media exceeds source limit")
                val bridge = MediaSourceBridge(source, currentCoroutineContext().minusKey(ContinuationInterceptor))
                val reference = StableRef.create(bridge); var handle = 0uL
                try {
                    memScoped {
                        val descriptor = allocArray<ULongVar>(3); descriptor[0] = size.toULong()
                        val pointers = descriptor.reinterpret<COpaquePointerVar>()
                        pointers[1] = reference.asCPointer(); pointers[2] = staticCFunction(::readMediaSource).reinterpret()
                        val id = alloc<ULongVar>(); id.value = 0uL
                        val json = options.json().encodeToByteArray()
                        val status = json.usePinned { api.open(descriptor, it.addressOf(0), json.size.toULong(), id.ptr) }
                        handle = id.value; api.check(status, bridge)
                    }
                    check(handle != 0uL)
                    NativeMediaDecoder(api, handle, reference, api.info(handle, options)).also { result.value = it }
                } catch (error: Throwable) {
                    try { if (handle != 0uL) api.check(api.destroy(handle)) }
                    catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
                    reference.dispose(); throw error
                }
            }
            currentCoroutineContext().ensureActive(); result.value = null; return driver
        } catch (error: Throwable) {
            withContext(NonCancellable) { try { result.getAndSet(null)?.closeAndJoin() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) } }
            throw error
        }
    }
    override suspend fun closeAndJoin() { withContext(NonCancellable + Dispatchers.IO) { api.library.close() } }
}
private class NativeMediaDecoder(
    private val api: MediaApi, id: ULong, private val reference: StableRef<MediaSourceBridge>, override val info: MediaAudioInfo,
) : MediaDecoderDriver {
    private val handle = atomic(id.toLong())
    private val closeGate = Mutex()
    private val bridge get() = reference.get()
    private fun id(): ULong = handle.value.takeIf { it != 0L }?.toULong() ?: throw mediaClosed()
    private suspend fun prepare() { bridge.context = currentCoroutineContext().minusKey(ContinuationInterceptor); bridge.failure = null }
    override fun stop() { handle.value.takeIf { it != 0L }?.let { api.stop(it.toULong()) } }
    override suspend fun read(destination: FloatArray, offsetFrames: Int, frames: Int): MediaAudioRead = withContext(Dispatchers.IO) {
        prepare()
        memScoped {
            val value = allocArray<ULongVar>(4)
            val status = destination.usePinned { api.read(id(), if (frames == 0) null else it.addressOf(offsetFrames * info.format.channels), (frames * info.format.channels).toULong(), value) }
            api.check(status, bridge)
            check(value[0] <= frames.toULong() && value[3] <= 1uL)
            MediaAudioRead(value[0].toInt(), signed(value[1]), signed(value[2]), value[3] != 0uL)
        }
    }
    override suspend fun seek(frame: Long): Long = withContext(Dispatchers.IO) {
        prepare(); memScoped { val value = alloc<ULongVar>(); value.value = 0uL; api.check(api.seek(id(), frame.toULong(), value.ptr), bridge); signed(value.value) }
    }
    override suspend fun closeAndJoin() = withContext(NonCancellable + Dispatchers.IO) {
        closeGate.withLock {
            val id = handle.value
            if (id != 0L) { api.check(api.destroy(id.toULong())); handle.value = 0; reference.dispose() }
        }
    }
}
private fun signed(value: ULong): Long = value.takeIf { it <= Long.MAX_VALUE.toULong() }?.toLong()
    ?: throw MediaException(MediaFailure.Limit, "Media position exceeds signed 64-bit time")
private class NativeVideoApi(private val api: MediaApi) {
    val open = api.library.symbol("nk_media_frame_decoder_open").reinterpret<CFunction<(COpaquePointer, CPointer<ByteVar>, ULong, CPointer<ULongVar>) -> Long>>()
    private val info = api.library.symbol("nk_media_frame_decoder_info_json").reinterpret<CFunction<(ULong, CPointer<ByteVar>?, ULong) -> Long>>()
    val read = api.library.symbol("nk_media_frame_decoder_read").reinterpret<CFunction<(ULong, CPointer<ByteVar>, ULong, CPointer<ULongVar>) -> Long>>()
    val seek = api.library.symbol("nk_media_frame_decoder_seek").reinterpret<CFunction<(ULong, Long, CPointer<LongVar>) -> Long>>()
    val stop = api.library.symbol("nk_media_frame_decoder_stop").reinterpret<CFunction<(ULong) -> Long>>()
    val destroy = api.library.symbol("nk_media_frame_decoder_destroy").reinterpret<CFunction<(ULong) -> Long>>()
    fun info(id: ULong, options: MediaVideoDecodeOptions): MediaVideoInfo {
        val size = info(id, null, 0uL); api.check(size)
        if (size !in 1..8192) throw MediaException(MediaFailure.Internal, "Invalid video metadata length")
        val bytes = ByteArray(size.toInt()); bytes.usePinned { api.check(info(id, it.addressOf(0), size.toULong())) }
        return mediaVideoInfo(bytes.decodeToString(throwOnInvalidSequence = true), options)
    }
}
private class NativeMediaVideoDecoder(
    private val api: MediaApi, private val video: NativeVideoApi, id: ULong,
    private val reference: StableRef<MediaSourceBridge>, override val info: MediaVideoInfo,
) : MediaVideoDecoderDriver {
    private val handle = atomic(id.toLong())
    private val closeGate = Mutex()
    private fun id(): ULong = handle.value.takeIf { it != 0L }?.toULong() ?: throw mediaClosed()
    override fun stop() { handle.value.takeIf { it != 0L }?.let { video.stop(it.toULong()) } }
    @OptIn(InternalCoroutinesApi::class)
    private suspend fun <T> operation(block: () -> T): T = withContext(Dispatchers.IO) {
        val bridge = reference.get(); bridge.context = currentCoroutineContext().minusKey(ContinuationInterceptor); bridge.failure = null
        val cancel = currentCoroutineContext()[Job]?.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { error -> if (error != null) stop() }
        try { currentCoroutineContext().ensureActive(); block() } finally { cancel?.dispose() }
    }
    override suspend fun read(destination: ByteArray, offsetBytes: Int): MediaVideoRead = operation {
        memScoped {
            val value = allocArray<ULongVar>(4)
            val status = destination.usePinned { video.read(id(), it.addressOf(offsetBytes), info.frameBytes.toULong(), value) }
            api.check(status, reference.get()); check(value[0] <= info.frameBytes.toULong() && value[3] <= 1uL)
            MediaVideoRead(value[0].toInt(), value[1].toLong(), signed(value[2]), value[3] != 0uL)
        }
    }
    override suspend fun seek(timestampNanos: Long): Long = operation {
        memScoped { val value = alloc<LongVar>(); value.value = 0L; api.check(video.seek(id(), timestampNanos, value.ptr), reference.get()); value.value }
    }
    override suspend fun closeAndJoin() = withContext(NonCancellable + Dispatchers.IO) {
        closeGate.withLock {
            val id = handle.value
            if (id != 0L) { api.check(video.destroy(id.toULong())); handle.value = 0; reference.dispose() }
        }
    }
}
internal actual suspend fun platformMediaFactory(): MediaFactory {
    val result = atomic<NativeMediaFactory?>(null)
    try {
        val factory = withContext(Dispatchers.IO) {
            val library = openMediaLibrary()
            try { NativeMediaFactory(MediaApi(library)).also { result.value = it } }
            catch (error: Throwable) { library.close(); throw error }
        }
        currentCoroutineContext().ensureActive(); result.value = null; return factory
    } catch (error: Throwable) {
        withContext(NonCancellable) { try { result.getAndSet(null)?.closeAndJoin() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) } }
        throw error
    }
}
