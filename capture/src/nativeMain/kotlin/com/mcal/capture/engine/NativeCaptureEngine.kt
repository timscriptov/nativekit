@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.capture.engine

import com.mcal.capture.*
import kotlinx.cinterop.*

private typealias Open = CFunction<(UInt, CPointer<ByteVar>?, ULong, UInt, UInt) -> ULong>
private typealias Poll = CFunction<(ULong, CPointer<LongVar>) -> Int>
private typealias Info = CFunction<(ULong, CPointer<ULongVar>) -> Int>
private typealias Copy = CFunction<(ULong, ULong, CPointer<ByteVar>, ULong) -> Int>
private typealias Set = CFunction<(ULong, UInt) -> Int>
private typealias Close = CFunction<(ULong) -> Unit>
private typealias Error = CFunction<(ULong, CPointer<ByteVar>, ULong) -> Int>
private typealias ClipCallback = CFunction<(COpaquePointer?, ULong, CPointer<IntVar>?, ULong) -> Int>
private typealias Finish = CFunction<(ULong, CPointer<ClipCallback>, COpaquePointer) -> Int>
private typealias ImageCallback = CFunction<(COpaquePointer?, CPointer<ByteVar>?, ULong) -> Int>
private typealias Jpeg = CFunction<(UInt, UInt, CPointer<ByteVar>, ULong, CPointer<ImageCallback>, COpaquePointer) -> Int>

/** Process-owned code library; device/session handles have separately awaited lifetimes. */
internal class NativeCaptureEngine internal constructor(private val lookup: (String) -> COpaquePointer) {
    private fun symbol(name: String): COpaquePointer = lookup(name)
    private val openFn = symbol("nk_capture_open").reinterpret<Open>()
    private val pollFn = symbol("nk_capture_poll").reinterpret<Poll>()
    private val infoFn = symbol("nk_capture_frame_info").reinterpret<Info>()
    private val copyFn = symbol("nk_capture_frame_copy").reinterpret<Copy>()
    private val pauseFn = symbol("nk_capture_pause").reinterpret<Set>()
    private val rotateFn = symbol("nk_capture_rotation").reinterpret<Set>()
    private val cancelFn = symbol("nk_capture_cancel").reinterpret<Close>()
    private val closeFn = symbol("nk_capture_close").reinterpret<Close>()
    private val errorFn = symbol("nk_capture_error").reinterpret<Error>()
    private val finishFn = symbol("nk_capture_finish").reinterpret<Finish>()
    private val jpegFn = symbol("nk_capture_jpeg").reinterpret<Jpeg>()
    init { check(symbol("nk_capture_abi_version").reinterpret<CFunction<() -> UInt>>()() == 1u) { "Incompatible capture ABI" } }

    private fun error(id: ULong = 0u): String {
        val bytes = ByteArray(4096)
        val count = bytes.usePinned { errorFn(id, it.addressOf(0), bytes.size.toULong()) }
        return if (count in 0..bytes.size) bytes.decodeToString(0, count) else "Native capture operation failed"
    }
    private fun check(code: Int) { if (code < 0) throw CaptureException(CaptureErrorCode.Device, error()) }
    fun open(kind: UInt, path: String?, rear: Boolean, rotation: Int): ULong {
        val bytes = path?.encodeToByteArray()
        val handle = if (bytes == null) openFn(kind, null, 0u, if (rear) 1u else 0u, rotation.toUInt())
            else bytes.usePinned { openFn(kind, it.addressOf(0), bytes.size.toULong(), if (rear) 1u else 0u, rotation.toUInt()) }
        if (handle == 0uL) throw CaptureException(CaptureErrorCode.Device, error())
        return handle
    }
    fun progress(handle: ULong): ClipProgress = memScoped {
        val out = allocArray<LongVar>(3); check(pollFn(handle, out))
        ClipProgress(durationMs = out[0], peak = out[1].toInt(), finished = out[2] == 3L || out[2] == 5L,
            error = if (out[2] == 4L) error(handle) else null)
    }
    fun frame(handle: ULong, after: Long, resource: String): VideoFrame? = memScoped {
        val out = allocArray<ULongVar>(4)
        val available = infoFn(handle, out); check(available)
        if (available == 0 || out[3] == after.toULong()) return@memScoped null
        val (w, h, count, serial) = listOf(out[0], out[1], out[2], out[3])
        require(w in 1uL..4096uL && h in 1uL..4096uL && count == w * h * 4u && serial in 1uL..Long.MAX_VALUE.toULong())
        val bytes = ByteArray(count.toInt())
        val result = bytes.usePinned { copyFn(handle, serial, it.addressOf(0), count) }; check(result)
        if (result == 0) null else VideoFrame(w.toInt(), h.toInt(), bytes, serial.toLong(), resource)
    }
    fun pause(handle: ULong, value: Boolean) { check(pauseFn(handle, if (value) 1u else 0u)) }
    fun rotation(handle: ULong, value: Int) { check(rotateFn(handle, value.toUInt())) }
    fun cancel(handle: ULong) { cancelFn(handle) }
    fun close(handle: ULong) { closeFn(handle) }
    fun finish(handle: ULong, path: String, mime: String): RecordedClip {
        val result = ClipBox()
        val ref = StableRef.create(result)
        try { check(finishFn(handle, staticCFunction(::clipResult), ref.asCPointer())) }
        finally { ref.dispose() }
        result.error?.let { throw it }
        return RecordedClip(path, mime, checkNotNull(result.duration), checkNotNull(result.waveform))
    }
    fun jpeg(frame: VideoFrame): ByteArray {
        require(frame.width > 0 && frame.height > 0 && frame.width.toLong() * frame.height * 4 == frame.rgba.size.toLong())
        val result = ImageBox(); val ref = StableRef.create(result)
        try { frame.rgba.usePinned { check(jpegFn(frame.width.toUInt(), frame.height.toUInt(), it.addressOf(0), frame.rgba.size.toULong(),
            staticCFunction(::imageResult), ref.asCPointer())) } }
        finally { ref.dispose() }
        result.error?.let { throw it }; return checkNotNull(result.bytes)
    }
    fun requireDesktopProbe() { symbol("nk_capture_capabilities"); symbol("nk_capture_probe_json") }
    fun capabilities(): CaptureCapabilities = memScoped {
        val out = allocArray<ULongVar>(8)
        val result = symbol("nk_capture_capabilities").reinterpret<CFunction<(CPointer<ULongVar>) -> Int>>()(out)
        if (result < 0) throw CaptureException(CaptureErrorCode.Unsupported, error())
        require(out[0] == 1uL && out[1] and 63uL == out[1]) { "Invalid capture capability ABI" }
        val flags = out[1].toInt()
        CaptureCapabilities(flags and 1 != 0, flags and 2 != 0, flags and 4 != 0,
            flags and 8 != 0, flags and 16 != 0, flags and 32 != 0)
    }
    fun probeManifest(): String {
        val probe = symbol("nk_capture_probe_json").reinterpret<CFunction<(CPointer<ByteVar>?, ULong) -> Int>>()
        // Devices can change between calls. Use the fixed maximum, avoiding a stale two-call size race.
        val bytes = ByteArray(1024 * 1024)
        val count = bytes.usePinned { probe(it.addressOf(0), bytes.size.toULong()) }
        check(count); require(count in 0..bytes.size)
        return bytes.decodeToString(0, count, throwOnInvalidSequence = true)
    }
    internal companion object {}

}
private class ClipBox { var duration: Long? = null; var waveform: List<Int>? = null; var error: Throwable? = null }
private class ImageBox { var bytes: ByteArray? = null; var error: Throwable? = null }
private fun clipResult(context: COpaquePointer?, duration: ULong, values: CPointer<IntVar>?, count: ULong): Int {
    val result = context?.asStableRef<ClipBox>()?.get() ?: return -1
    return try {
        require(duration <= Long.MAX_VALUE.toULong() && count <= 4096u && (count == 0uL || values != null))
        result.duration = duration.toLong(); result.waveform = List(count.toInt()) { values!![it] }; 0
    } catch (error: Throwable) { result.error = error; -1 }
}
private fun imageResult(context: COpaquePointer?, bytes: CPointer<ByteVar>?, count: ULong): Int {
    val result = context?.asStableRef<ImageBox>()?.get() ?: return -1
    return try {
        require(bytes != null && count in 1uL..(64uL * 1024u * 1024u)); result.bytes = bytes.readBytes(count.toInt()); 0
    } catch (error: Throwable) { result.error = error; -1 }
}
