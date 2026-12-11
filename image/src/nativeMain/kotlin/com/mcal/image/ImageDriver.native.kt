@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.coroutines.DelicateCoroutinesApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.mcal.image

import kotlinx.cinterop.*
import kotlinx.coroutines.*

private typealias Open = CFunction<(CPointer<ByteVar>?, ULong, COpaquePointer, CPointer<COpaquePointerVar>) -> Int>
private typealias Info = CFunction<(COpaquePointer, COpaquePointer) -> Int>
private typealias Frame = CFunction<(COpaquePointer, CPointer<ByteVar>, ULong, CPointer<UIntVar>) -> Int>
private typealias Close = CFunction<(COpaquePointer) -> Int>
private typealias Error = CFunction<(CPointer<ByteVar>?, ULong) -> ULong>
private class Api(val library: ImageLibrary) {
    val version = library.symbol("nk_image_abi_version").reinterpret<CFunction<() -> UInt>>()
    val open = library.symbol("nk_image_open").reinterpret<Open>()
    val info = library.symbol("nk_image_get_info").reinterpret<Info>()
    val frame = library.symbol("nk_image_frame").reinterpret<Frame>()
    val close = library.symbol("nk_image_close").reinterpret<Close>()
    val error = library.symbol("nk_image_copy_error").reinterpret<Error>()
    private val reset by lazy {
        try { library.symbol("nk_image_decoder_reset").reinterpret<Close>() }
        catch(error: Throwable) { throw ImageResetUnsupportedException() }
    }
    fun reset(handle: COpaquePointer) { check(reset.invoke(handle)) }
    fun check(status: Int) {
        if (status >= 0) return
        val message = memScoped {
            val size = error(null, 0u).coerceIn(1uL, 4096uL).toInt()
            val buffer = allocArray<ByteVar>(size)
            error(buffer, size.toULong()); buffer.toKString()
        }
        throw ImageException(message)
    }
}
private class NativeImageDriver(private val api: Api, private val handle: COpaquePointer, override val info: ImageInfo, private val worker: CloseableCoroutineDispatcher) : ImageDriver {
    override suspend fun next(): ImageFrame? = withContext(NonCancellable + worker) {
        memScoped {
            val size = (info.width.toLong() * info.height * 4).toInt()
            val pixels = ByteArray(size); val delay = alloc<UIntVar>()
            val result = pixels.usePinned { api.frame(handle, it.addressOf(0), pixels.size.toULong(), delay.ptr) }
            api.check(result)
            if (result == 1) null else ImageFrame(pixels, delay.value.toInt())
        }
    }
    override suspend fun reset(): Unit = withContext(NonCancellable + worker) { api.reset(handle) }
    override suspend fun close(): Unit = withContext(NonCancellable) {
        try { withContext(worker) {
            var failure: Throwable? = null
            try { api.check(api.close(handle)) } catch (e: Throwable) { failure = e }
            try { api.library.close() } catch (e: Throwable) { if (failure == null) failure = e else failure.addSuppressed(e) }
            failure?.let { throw it }
            Unit
        } } finally { worker.close() }
    }
}
internal actual suspend fun openImageDriver(encoded: ByteArray, limits: ImageLimits): ImageDriver = withContext(NonCancellable) {
    val worker = newSingleThreadContext("NativeKit-image")
    try { withContext(worker) {
        val library = openImageLibrary(imageRuntimeLibraryPath(currentCoroutineContext(),::configuredImageLibrary))
        var handle: COpaquePointer? = null
        try {
            val api = Api(library); check(api.version() == 1u) { "Unsupported image ABI" }
            check(sizeOf<COpaquePointerVar>() == 8L) { "NativeKit targets 64-bit hosts" }
            val info = memScoped {
                val raw = allocArray<ULongVar>(4)
                raw[0] = limits.maxEncodedBytes.toULong(); raw[1] = limits.maxDecodeBytes.toULong()
                val values = raw.reinterpret<UIntVar>()
                values[4] = limits.maxDimension.toUInt(); values[5] = limits.maxFrames.toUInt(); values[6] = limits.maxFrameDurationMillis.toUInt(); values[7] = 0u
                val out = alloc<COpaquePointerVar>(); out.value = null
                encoded.usePinned { api.check(api.open(it.addressOf(0), encoded.size.toULong(), raw, out.ptr)) }
                handle = checkNotNull(out.value)
                val record = allocArray<UIntVar>(4); api.check(api.info(handle!!, record))
                val width = record[0].toLong(); val height = record[1].toLong()
                check(width in 1..limits.maxDimension.toLong() && height in 1..limits.maxDimension.toLong() && width * height * 4 <= Int.MAX_VALUE)
                val format = when (record[3].toInt()) { 1 -> ImageFormat.Png; 2 -> ImageFormat.Jpeg; 3 -> ImageFormat.Gif; 4 -> ImageFormat.WebP; else -> error("Unknown image format") }
                ImageInfo(width.toInt(), height.toInt(), record[2] != 0u, format)
            }
            NativeImageDriver(api, handle!!, info, worker)
        } catch (error: Throwable) {
            handle?.let { try { Api(library).check(Api(library).close(it)) } catch (close: Throwable) { error.addSuppressed(close) } }
            try { library.close() } catch (close: Throwable) { error.addSuppressed(close) }
            throw error
        }
    } } catch (error: Throwable) { worker.close(); throw error }
}
