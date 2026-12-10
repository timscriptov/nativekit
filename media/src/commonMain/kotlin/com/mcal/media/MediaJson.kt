package com.mcal.media

import com.mcal.audio.PcmFormat
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*

internal fun MediaDecodeOptions.json(): String = buildJsonObject {
    put("track_id", trackId?.let { JsonPrimitive(it.toLong()) } ?: JsonNull)
    put("maximum_source_bytes", maximumSourceBytes); put("maximum_io_bytes", maximumIoBytesPerOperation)
    put("maximum_packets", maximumPacketsPerOperation); put("maximum_packet_bytes", maximumPacketBytes)
    put("maximum_packet_frames", maximumPacketFrames); put("maximum_channels", maximumChannels); put("maximum_sample_rate", maximumSampleRate)
}.toString()
internal fun MediaVideoDecodeOptions.json(): String = buildJsonObject {
    put("track_id", trackId?.let { JsonPrimitive(it.toLong()) } ?: JsonNull)
    put("maximum_source_bytes", maximumSourceBytes); put("maximum_io_bytes", maximumIoBytesPerOperation)
    put("maximum_packets", maximumPacketsPerOperation); put("maximum_packet_bytes", maximumPacketBytes)
    put("maximum_width", maximumWidth); put("maximum_height", maximumHeight)
}.toString()
internal fun MediaVideoDecodeOptions.nativeVideoJson(): String = buildJsonObject {
    put("demux", Json.parseToJsonElement(json()))
    put("maximum_buffered_frames", maximumBufferedFrames)
    put("hardware_preference", hardwarePreference.name)
}.toString()
internal fun mediaVideoInfo(value: String, options: MediaVideoDecodeOptions, backend: String? = null): MediaVideoInfo {
    try {
        require(value.length <= 8192)
        val json = Json.parseToJsonElement(value).jsonObject
        fun number(key: String): Long = json[key]?.jsonPrimitive?.longOrNull ?: throw MediaException(MediaFailure.Limit, "Invalid video $key")
        fun text(key: String): String = json[key]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it.length <= 256 }
            ?: throw MediaException(MediaFailure.Internal, "Invalid video $key")
        val width=number("width"); val height=number("height"); val track=number("track_id"); val accuracy=number("position_accuracy_nanos")
        require(width in 1..options.maximumWidth.toLong() && height in 1..options.maximumHeight.toLong() && track in 0..UInt.MAX_VALUE.toLong() && accuracy>0)
        val duration=if(json["duration_nanos"]==JsonNull)null else number("duration_nanos").also { require(it>=0) }
        val hardware = when (val flag = json["hardware_accelerated"]) {
            null, JsonNull -> null
            else -> flag.jsonPrimitive.booleanOrNull ?: throw MediaException(MediaFailure.Internal, "Invalid video hardware flag")
        }
        return MediaVideoInfo(track.toUInt(),width.toInt(),height.toInt(),text("container"),text("codec"),duration,number("first_timestamp_nanos"),accuracy,backend ?: text("backend"),hardware)
    } catch (error: MediaException) { throw error }
    catch (error: Throwable) { throw MediaException(MediaFailure.Internal, "Invalid video driver metadata", error) }
}
internal fun mediaInfo(value: String, options: MediaDecodeOptions): MediaAudioInfo {
    try {
        require(value.length <= 8192)
        val json = Json.parseToJsonElement(value).jsonObject
        fun number(key: String): Long = json[key]?.jsonPrimitive?.longOrNull?.takeIf { it >= 0 }
            ?: throw MediaException(MediaFailure.Limit, "Invalid or oversized media $key")
        fun optional(key: String): Long? = if (json[key] == JsonNull) null else number(key)
        fun text(key: String): String = json[key]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it.length <= 4096 }
            ?: throw MediaException(MediaFailure.Internal, "Invalid media $key")
        val rate = number("sample_rate"); val channels = number("channels"); val track = number("track_id")
        require(rate in 8000..options.maximumSampleRate.toLong() && channels in 1..options.maximumChannels.toLong() && track <= UInt.MAX_VALUE.toLong())
        val accuracy = number("position_accuracy_frames"); require(accuracy > 0)
        return MediaAudioInfo(track.toUInt(), PcmFormat(rate.toInt(), channels.toInt()), text("container"), text("codec"), text("channel_layout"),
            optional("total_frames"), optional("duration_nanos"), number("first_frame"), accuracy)
    } catch (error: MediaException) { throw error }
    catch (error: Throwable) { throw MediaException(MediaFailure.Internal, "Invalid media driver metadata", error) }
}
internal fun mediaError(value: String): MediaException = try {
    val json = Json.parseToJsonElement(value).jsonObject
    val kind = MediaFailure.entries.firstOrNull { it.name == json["kind"]?.jsonPrimitive?.content } ?: MediaFailure.Internal
    MediaException(kind, json["message"]?.jsonPrimitive?.content?.take(4096) ?: "Media driver failed")
} catch (error: Throwable) { MediaException(MediaFailure.Internal, "Invalid media error", error) }
internal fun mediaSourceError(error: Throwable): Throwable = when {
    error is CancellationException -> error
    error is MediaException && error.kind in listOf(MediaFailure.Io, MediaFailure.Decode, MediaFailure.Limit) -> error
    else -> MediaException(MediaFailure.Io, error.message ?: "Media source failed", error)
}
