@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.qr

import kotlinx.cinterop.*
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

private typealias Encode = CFunction<(CPointer<ByteVar>?, ULong, UInt, UInt, COpaquePointer, CPointer<ByteVar>, ULong) -> Int>
private typealias Create = CFunction<(CPointer<ULongVar>) -> Int>
private typealias Destroy = CFunction<(ULong) -> Int>
private typealias Decode = CFunction<(ULong, UInt, UInt, ULong, UInt, CPointer<ByteVar>, ULong, CPointer<UIntVar>) -> Int>
private typealias Info = CFunction<(ULong, UInt, COpaquePointer) -> Int>
private typealias Copy = CFunction<(ULong, UInt, CPointer<ByteVar>?, ULong) -> Int>

private class QrApi(val library: QrLibrary) {
    val version = library.symbol("nk_qr_abi_version").reinterpret<CFunction<() -> UInt>>()
    val lastError = library.symbol("nk_qr_last_error").reinterpret<CFunction<() -> CPointer<ByteVar>?>>()
    val encode = library.symbol("nk_qr_encode").reinterpret<Encode>()
    val create = library.symbol("nk_qr_decoder_create").reinterpret<Create>()
    val destroy = library.symbol("nk_qr_decoder_destroy").reinterpret<Destroy>()
    val decode = library.symbol("nk_qr_decode").reinterpret<Decode>()
    val info = library.symbol("nk_qr_result_info").reinterpret<Info>()
    val copy = library.symbol("nk_qr_result_copy").reinterpret<Copy>()
    fun failure(status: Int): QrException = QrException(status, lastError()?.toKString() ?: "QR operation failed ($status)")
    fun check(status: Int) { if (status != 0) throw failure(status) }
}

/** CPU codec with serialized calls and disposal. Does not open a camera or use a JVM. */
internal class NativeQrCodec private constructor(private val api: QrApi, private val handle: ULong) : QrCodec {
    private val lock = SynchronizedObject()
    private var closed = false
    private fun alive() {
        check(!closed) { "QR codec is closed" }
    }
    override fun encodeText(text: String, correction: QrErrorCorrection): QrCode = encode(qrTextBytes(text), 0u, correction)
    override fun encodeBytes(bytes: ByteArray, correction: QrErrorCorrection): QrCode = encode(bytes, 1u, correction)
    private fun encode(bytes: ByteArray, mode: UInt, correction: QrErrorCorrection): QrCode = synchronized(lock) { memScoped {
        alive()
        require(bytes.size <= if (mode == 0u) QrLimits.MAX_TEXT_BYTES else QrLimits.MAX_BINARY_BYTES) { "QR payload is too large" }
        val info = allocArray<UIntVar>(2)
        val cells = ByteArray(QrLimits.MAX_SIZE * QrLimits.MAX_SIZE)
        bytes.usePinned { input -> cells.usePinned { output ->
            api.check(api.encode(if (bytes.isEmpty()) null else input.addressOf(0), bytes.size.toULong(), mode,
                correction.ordinal.toUInt(), info, output.addressOf(0), cells.size.toULong()))
        } }
        val size = info[0].toInt()
        val length = info[1].toInt()
        check(size in 21..QrLimits.MAX_SIZE && length == size * size) { "Invalid QR matrix from native library" }
        QrCode(size, cells.copyOf(length))
    } }
    override fun decodeLuma(width: Int, height: Int, pixels: ByteArray, rowStride: Int): List<QrDetection> = decode(width, height, pixels, rowStride, 1)
    override fun decodeRgba(width: Int, height: Int, pixels: ByteArray, rowStride: Int): List<QrDetection> = decode(width, height, pixels, rowStride, 4)
    private fun decode(width: Int, height: Int, pixels: ByteArray, rowStride: Int, channels: Int): List<QrDetection> = synchronized(lock) { memScoped {
        alive()
        val length = qrImageBytes(width, height, rowStride, channels, pixels.size)
        val count = alloc<UIntVar>()
        pixels.usePinned { api.check(api.decode(handle, width.toUInt(), height.toUInt(), rowStride.toULong(), channels.toUInt(), it.addressOf(0), length.toULong(), count.ptr)) }
        check(count.value <= QrLimits.MAX_CODES.toUInt()) { "Invalid QR result count" }
        val info = allocArray<UIntVar>(10)
        List(count.value.toInt()) { index ->
            api.check(api.info(handle, index.toUInt(), info))
            check(info[0] <= QrLimits.MAX_TEXT_BYTES.toUInt() && info[1] == 0u) { "Invalid QR result from native library" }
            val bytes = ByteArray(info[0].toInt())
            bytes.usePinned { api.check(api.copy(handle, index.toUInt(), if (bytes.isEmpty()) null else it.addressOf(0), bytes.size.toULong())) }
            val points = info.reinterpret<IntVar>()
            QrDetection(bytes, List(4) { QrPoint(points[2 + it * 2], points[3 + it * 2]) })
        }
    } }
    override fun close(): Unit = synchronized(lock) {
        if (closed) return@synchronized
        val status = api.destroy(handle)
        val failure = if (status == 0) null else api.failure(status)
        closed = true
        try { api.library.close() } catch (cleanup: Throwable) { if (failure == null) throw cleanup else failure.addSuppressed(cleanup) }
        failure?.let { throw it }
    }
    public companion object {
        public fun factory(libraryPath: String? = null): QrCodecFactory = QrCodecFactory { open(libraryPath) }
        public fun open(libraryPath: String? = null): NativeQrCodec {
            check(sizeOf<COpaquePointerVar>() == 8L) { "NativeKit currently targets 64-bit native platforms" }
            val library = openQrLibrary(libraryPath)
            var api: QrApi? = null
            var handle = 0uL
            try {
                val calls = QrApi(library); api = calls
                check(calls.version() == 1u) { "Unsupported QR ABI" }
                handle = memScoped { val out = alloc<ULongVar>(); out.value = 0u; calls.check(calls.create(out.ptr)); out.value }
                check(handle != 0uL) { "Native library returned an empty QR decoder" }
                return NativeQrCodec(calls, handle)
            } catch (error: Throwable) {
                if (handle != 0uL) try { api!!.check(api.destroy(handle)) } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
                try { library.close() } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
                throw error
            }
        }
    }
}
