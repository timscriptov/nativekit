package com.mcal.browser

import kotlin.js.*
import kotlinx.coroutines.await
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64

external object TeleMesh : JsAny {
    fun call(operation:String,arguments:String):String
    fun request(operation:String,arguments:String):Promise<JsString>
    fun listen(callback:(String)->Unit)
    fun frame(callback:(Double)->Unit)
}
object Browser {
    val json=Json{ignoreUnknownKeys=true}
    private fun arguments(values:Array<out Pair<String,Any?>>)=buildJsonObject{values.forEach{(key,value)->put(key,when(value){
        null->JsonNull;is JsonElement->value;is String->JsonPrimitive(value);is Boolean->JsonPrimitive(value);is Number->JsonPrimitive(value);is ByteArray->JsonPrimitive(Base64.encode(value));else->error("Unsupported browser argument: $key")
    })}}.toString()
    fun call(operation:String,vararg values:Pair<String,Any?>):JsonElement=json.parseToJsonElement(TeleMesh.call(operation,arguments(values)))
    private var requestSequence=0
    suspend fun request(operation:String,vararg values:Pair<String,Any?>):JsonElement {
        val id=(++requestSequence).toString()
        return try{json.parseToJsonElement(TeleMesh.request(operation,arguments(arrayOf(*values,"_request" to id))).await().toString())}
        catch(e:CancellationException){TeleMesh.call("request.cancel",arguments(arrayOf("id" to id)));throw e}
    }
    fun event(callback:(JsonObject)->Unit)=TeleMesh.listen{callback(json.parseToJsonElement(it).jsonObject)}
    fun frame(callback:(Double)->Unit)=TeleMesh.frame(callback)
}
fun JsonElement.string():String=jsonPrimitive.content
fun JsonObject.string(key:String):String=getValue(key).jsonPrimitive.content
fun JsonObject.int(key:String):Int=getValue(key).jsonPrimitive.int
fun JsonObject.long(key:String):Long=getValue(key).jsonPrimitive.long
fun JsonObject.bool(key:String):Boolean=getValue(key).jsonPrimitive.boolean
fun JsonObject.bytes(key:String):ByteArray=Base64.decode(string(key))
