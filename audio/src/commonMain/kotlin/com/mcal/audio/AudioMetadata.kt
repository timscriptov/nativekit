package com.mcal.audio
import kotlinx.serialization.json.*
internal data class AudioHead(val format: PcmFormat, val deviceId: String, val queueFrames: Int, val callbackFrames: Int?)
internal fun audioHead(value: JsonObject): AudioHead = AudioHead(PcmFormat(value.getValue("sampleRate").jsonPrimitive.int, value.getValue("channels").jsonPrimitive.int),
    value.getValue("deviceId").jsonPrimitive.content, value.getValue("queueFrames").jsonPrimitive.int, value["callbackFrames"]?.jsonPrimitive?.intOrNull)
internal fun audioStats(value: JsonObject): AudioStats {
    fun number(name: String) = value.getValue(name).jsonPrimitive.long
    return AudioStats(number("submittedFrames"), number("processedFrames"), number("deviceFrames"), number("lostFrames"), number("xruns"), number("latencyNanos"), number("clockNanos"))
}
internal fun audioDevices(value: JsonObject): AudioDeviceCatalog = AudioDeviceCatalog(value.getValue("generation").jsonPrimitive.long,
    value.getValue("host").jsonPrimitive.content, value.getValue("devices").jsonArray.map { element ->
        val d = element.jsonObject
        fun flag(name: String) = d.getValue(name).jsonPrimitive.boolean
        AudioDevice(d.getValue("id").jsonPrimitive.content, d.getValue("name").jsonPrimitive.content, flag("input"), flag("output"), flag("defaultInput"), flag("defaultOutput"))
    }, value.getValue("truncated").jsonPrimitive.boolean)
internal fun audioFailure(text: String): AudioException = try {
    val value = Json.parseToJsonElement(text).jsonObject
    AudioException(AudioFailure.entries.firstOrNull { it.name.equals(value.getValue("kind").jsonPrimitive.content, true) } ?: AudioFailure.Internal,
        value.getValue("message").jsonPrimitive.content)
} catch (error: Exception) { AudioException(AudioFailure.Internal, "Invalid audio error metadata", error) }
