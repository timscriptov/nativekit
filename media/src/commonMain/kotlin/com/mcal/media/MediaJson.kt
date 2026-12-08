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
