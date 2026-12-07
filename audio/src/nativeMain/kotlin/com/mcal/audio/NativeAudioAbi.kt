@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.audio

import kotlinx.cinterop.*
import kotlinx.serialization.json.*

internal typealias AudioWake = CPointer<CFunction<(COpaquePointer?) -> Unit>>
internal class NativeAudioAbi(val library: AudioLibrary) {
    private inline fun <reified T : CPointed> symbol(name: String): CPointer<T> = library.symbol(name).reinterpret()
    private val versionFn = symbol<CFunction<() -> UInt>>("nk_audio_abi_version")
    private val errorFn = symbol<CFunction<(CPointer<ByteVar>?, ULong) -> Long>>("nk_audio_error_copy_json")
    private val createFn = symbol<CFunction<(CPointer<ByteVar>, ULong) -> Long>>("nk_audio_runtime_create")
    private val wakeFn = symbol<CFunction<(ULong, AudioWake, COpaquePointer) -> Long>>("nk_audio_runtime_set_waker")
    private val stateFn = symbol<CFunction<(ULong) -> Long>>("nk_audio_runtime_state")
    private val nowFn = symbol<CFunction<(ULong) -> Long>>("nk_audio_runtime_now_ns")
    private val failureFn = symbol<CFunction<(ULong, CPointer<ByteVar>?, ULong) -> Long>>("nk_audio_runtime_error_copy_json")
    private val devicesFn = symbol<CFunction<(ULong, CPointer<ByteVar>?, ULong) -> Long>>("nk_audio_devices_copy_json")
    private val refreshFn = symbol<CFunction<(ULong) -> Long>>("nk_audio_devices_refresh")
    private val closeFn = symbol<CFunction<(ULong) -> Long>>("nk_audio_runtime_close")
    private val releaseFn = symbol<CFunction<(ULong) -> Long>>("nk_audio_runtime_release")
    private val openFn = symbol<CFunction<(ULong, CPointer<ByteVar>, ULong) -> Long>>("nk_audio_stream_open")
    private val streamStateFn = symbol<CFunction<(ULong) -> Long>>("nk_audio_stream_state")
    private val headFn = symbol<CFunction<(ULong, CPointer<ByteVar>?, ULong) -> Long>>("nk_audio_stream_head_copy_json")
    private val statsFn = symbol<CFunction<(ULong, CPointer<ByteVar>?, ULong) -> Long>>("nk_audio_stream_stats_copy_json")
    private val stopFn = symbol<CFunction<(ULong) -> Long>>("nk_audio_stream_close")
    private val finishedFn = symbol<CFunction<(ULong) -> Long>>("nk_audio_stream_finished")
    private val dropFn = symbol<CFunction<(ULong) -> Long>>("nk_audio_stream_release")
    private val writeFn = symbol<CFunction<(ULong, CPointer<FloatVar>?, ULong) -> Long>>("nk_audio_output_write")
    private val readFn = symbol<CFunction<(ULong, CPointer<FloatVar>?, ULong, CPointer<ULongVar>, CPointer<ULongVar>, CPointer<ULongVar>) -> Long>>("nk_audio_input_read")
    private val androidFn = symbol<CFunction<(COpaquePointer, COpaquePointer) -> Long>>("nk_audio_android_initialize")
    init { check(versionFn() == 1u) { "Incompatible NativeKit audio runtime" } }
    fun initializeAndroid(vm: COpaquePointer, context: COpaquePointer) { check(checked(androidFn(vm, context)) == 0L) }
    private fun checked(value: Long): Long {
        if (value == -2L) {
            val length = errorFn(null, 0u)
            if (length !in 1..256L * 1024) throw AudioException(AudioFailure.Internal, "Missing native audio error")
            val bytes = ByteArray(length.toInt())
            if (bytes.usePinned { errorFn(it.addressOf(0), bytes.size.toULong()) } != length)
                throw AudioException(AudioFailure.Internal, "Cannot copy native audio error")
            throw audioFailure(bytes.decodeToString())
        }
        check(value >= -1L); return value
    }
    private fun json(copy: (CPointer<ByteVar>?, ULong) -> Long): JsonObject? {
        repeat(8) {
            val size = checked(copy(null, 0u))
            if (size == 0L) return null
            check(size in 1..256L * 1024) { "Invalid audio metadata length" }
            val data = ByteArray(size.toInt())
            val actual = data.usePinned { checked(copy(it.addressOf(0), data.size.toULong())) }
            if (actual == size) return Json.parseToJsonElement(data.decodeToString(throwOnInvalidSequence = true)).jsonObject
        }
        throw AudioException(AudioFailure.Backend, "Audio metadata did not stabilize")
    }
    fun create(options: AudioRuntimeOptions): ULong {
        val bytes = buildJsonObject { put("maximumStreams", options.maximumStreams); put("maximumBufferBytes", options.maximumBufferBytes); put("maximumDevices", options.maximumDevices) }.toString().encodeToByteArray()
        return bytes.usePinned { checked(createFn(it.addressOf(0), bytes.size.toULong())) }.also { check(it > 0) }.toULong()
    }
    fun setWake(id: ULong, function: AudioWake, data: COpaquePointer) { check(checked(wakeFn(id, function, data)) == 0L) }
    fun state(id: ULong): Int = checked(stateFn(id)).toInt()
    fun now(id: ULong): Long = checked(nowFn(id))
    fun failure(id: ULong): AudioException = json { p,n -> failureFn(id,p,n) }?.toString()?.let(::audioFailure)
        ?: AudioException(AudioFailure.Internal, "Native audio initialization failed")
    fun devices(id: ULong): AudioDeviceCatalog? = json { p,n -> devicesFn(id,p,n) }?.let(::audioDevices)
    fun refresh(id: ULong) { check(checked(refreshFn(id)) == 0L) }
    fun close(id: ULong): Boolean = checked(closeFn(id)) == 0L
    fun release(id: ULong): Boolean = checked(releaseFn(id)) == 0L
    fun open(id: ULong, input: Boolean, options: AudioStreamOptions): ULong {
        val bytes = buildJsonObject {
            put("direction", if (input) "input" else "output")
            options.deviceId?.let { put("deviceId", it) }; options.sampleRate?.let { put("sampleRate", it) }
            options.channels?.let { put("channels", it) }; options.bufferFrames?.let { put("bufferFrames", it) }; put("queueFrames", options.queueFrames)
        }.toString().encodeToByteArray()
        return bytes.usePinned { checked(openFn(id, it.addressOf(0), bytes.size.toULong())) }.also { check(it > 0) }.toULong()
    }
    fun streamState(id: ULong): Int = checked(streamStateFn(id)).toInt()
    fun head(id: ULong): AudioHead? = json { p,n -> headFn(id,p,n) }?.let(::audioHead)
    fun stats(id: ULong): AudioStats = audioStats(checkNotNull(json { p,n -> statsFn(id,p,n) }))
    fun stop(id: ULong) { check(checked(stopFn(id)) == 0L) }
    fun finished(id: ULong): Boolean = checked(finishedFn(id)) == 1L
    fun drop(id: ULong): Boolean = checked(dropFn(id)) == 0L
    fun write(id: ULong, data: FloatArray, offset: Int, frames: Int): Int = data.usePinned { checked(writeFn(id, it.addressOf(offset), frames.toULong())).toInt() }
    fun read(id: ULong, data: FloatArray, offset: Int, frames: Int): AudioRead = memScoped {
        val position = alloc<ULongVar>(); val stamp = alloc<ULongVar>(); val skipped = alloc<ULongVar>()
        val count = data.usePinned { checked(readFn(id,it.addressOf(offset),frames.toULong(),position.ptr,stamp.ptr,skipped.ptr)).toInt() }
        AudioRead(count, position.value.toLong(), stamp.value.toLong(), skipped.value.toLong())
    }
}
