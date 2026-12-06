package com.mcal.qr

/** Limits shared by the Kotlin, native and browser APIs. No camera or file handle is retained. */
public object QrLimits {
    public const val MAX_TEXT_BYTES: Int = 7089
    public const val MAX_BINARY_BYTES: Int = 2953
    public const val MAX_SIZE: Int = 177
    public const val MAX_CODES: Int = 64
    public const val MAX_IMAGE_EDGE: Int = 16384
    public const val MAX_IMAGE_PIXELS: Int = 16 * 1024 * 1024
    public const val MAX_INPUT_BYTES: Int = 128 * 1024 * 1024
}

public enum class QrErrorCorrection { Low, Medium, Quartile, High }
public class QrException(public val status: Int, message: String) : IllegalStateException(message)
public data class QrPoint(public val x: Int, public val y: Int)

/** Immutable row-major 0/1 modules, without a quiet zone. Use get in drawing loops. */
public class QrCode(public val size: Int, modules: ByteArray) {
    private val values: ByteArray
    init {
        require(size in 21..QrLimits.MAX_SIZE && (size - 21) % 4 == 0) { "Invalid QR version size" }
        require(modules.size == size * size && modules.all { it == 0.toByte() || it == 1.toByte() }) { "Invalid QR modules" }
        values = modules.copyOf()
    }
    public operator fun get(x: Int, y: Int): Boolean {
        require(x in 0 until size && y in 0 until size)
        return values[y * size + x] != 0.toByte()
    }
    public fun modules(): ByteArray = values.copyOf()

    /** New grayscale pixels, including a white quiet zone in module units. */
    public fun raster(scale: Int = 4, quietZone: Int = 4): QrRaster {
        require(scale > 0 && quietZone >= 0)
        val edge = (size.toLong() + 2L * quietZone) * scale
        require(edge in 1..QrLimits.MAX_IMAGE_EDGE.toLong() && edge * edge <= QrLimits.MAX_IMAGE_PIXELS) { "QR raster is too large" }
        val width = edge.toInt()
        val pixels = ByteArray(width * width) { -1 }
        val offset = quietZone * scale
        for (y in 0 until size) for (x in 0 until size) if (values[y * size + x] != 0.toByte()) {
            repeat(scale) { row ->
                val start = (offset + y * scale + row) * width + offset + x * scale
                pixels.fill(0, start, start + scale)
            }
        }
        return QrRaster(width, width, pixels)
    }
    override fun equals(other: Any?): Boolean = other is QrCode && size == other.size && values.contentEquals(other.values)
    override fun hashCode(): Int = 31 * size + values.contentHashCode()
}

/** Caller-owned grayscale pixels. Mutating a raster never changes its QrCode. */
public data class QrRaster(public val width: Int, public val height: Int, public val pixels: ByteArray)

/** Owned payload and four image-space corners. Later decodes cannot invalidate this result. */
public class QrDetection(payload: ByteArray, corners: List<QrPoint>) {
    private val bytes = payload.copyOf()
    private val points = corners.toList()
    init {
        require(bytes.size <= QrLimits.MAX_TEXT_BYTES && points.size == 4)
    }
    public val payload: ByteArray get() = bytes.copyOf()
    public val corners: List<QrPoint> get() = points.toList()
    /** Null for non-UTF-8 binary content; no replacement characters are inserted. */
    public fun textOrNull(): String? = try { bytes.decodeToString(throwOnInvalidSequence = true) }
        catch (_: CharacterCodingException) { null }
}

/**
 * Synchronous CPU work. Reuse on a worker, then close when its owner is disposed.
 * Native calls are serialized, including close, and may move between coroutine workers.
 * Image rows may be padded; trailing bytes after the last row are ignored.
 * Use a worker for large images and keep camera queues bounded to the latest frame.
 */
public interface QrCodec : AutoCloseable {
    public fun encodeText(text: String, correction: QrErrorCorrection = QrErrorCorrection.Medium): QrCode
    public fun encodeBytes(bytes: ByteArray, correction: QrErrorCorrection = QrErrorCorrection.Medium): QrCode
    public fun decodeLuma(width: Int, height: Int, pixels: ByteArray, rowStride: Int = width): List<QrDetection>
    public fun decodeRgba(width: Int, height: Int, pixels: ByteArray, rowStride: Int = width * 4): List<QrDetection>

    public companion object {
        /** Opens an owned CPU codec using the packaged runtime on the current host. */
        public suspend fun open(): QrCodec = platformQrCodec()
    }
}

internal expect suspend fun platformQrCodec(): QrCodec

/** A factory can be shared by screens; each codec owns its mutable recognition state. */
public fun interface QrCodecFactory { public fun create(): QrCodec }

/** Loaded code and an owned factory; created codecs have independent lifetimes. */
public interface QrRuntime : QrCodecFactory, AutoCloseable {
    public companion object {
        public suspend fun open(): QrRuntime = platformQrRuntime()
    }
}

internal expect suspend fun platformQrRuntime(): QrRuntime

internal fun qrImageBytes(width: Int, height: Int, rowStride: Int, channels: Int, available: Int): Int {
    require(width in 1..QrLimits.MAX_IMAGE_EDGE && height in 1..QrLimits.MAX_IMAGE_EDGE &&
        width.toLong() * height <= QrLimits.MAX_IMAGE_PIXELS) { "Invalid QR image dimensions" }
    val row = width * channels
    require(rowStride >= row) { "QR row stride is too short" }
    val required = (height - 1L) * rowStride + row
    require(required <= QrLimits.MAX_INPUT_BYTES && required <= available) { "QR image is truncated or too large" }
    return required.toInt()
}

internal fun qrTextBytes(text: String): ByteArray {
    require(text.length <= QrLimits.MAX_TEXT_BYTES) { "QR payload is too large" }
    return text.encodeToByteArray(throwOnInvalidSequence = true)
}
