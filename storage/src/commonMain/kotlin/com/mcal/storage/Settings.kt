package com.mcal.storage

import com.mcal.io.IoResource

/** Persisted typed values. A type mismatch is explicit; values never silently coerce. */
public class Settings internal constructor(private val database: KeyValueDatabase) : IoResource {
    public suspend fun string(key: String, default: String? = null): String? = edit { string(key,default) }
    public suspend fun boolean(key: String, default: Boolean = false): Boolean = edit { boolean(key,default) }
    public suspend fun long(key: String, default: Long = 0): Long = edit { long(key,default) }
    public suspend fun double(key: String, default: Double = 0.0): Double = edit { double(key,default) }
    public suspend fun bytes(key: String): ByteArray? = edit { bytes(key) }
    public suspend fun <T> edit(block: suspend SettingsEditor.() -> T): T = database.transaction { SettingsEditor(this).block() }
    override suspend fun close() { database.close() }
    public companion object {
        public suspend fun open(applicationId: String, name: String = "default"): Settings = Settings(KeyValueDatabase.open(applicationId,"settings_$name"))
    }
}
public class SettingsEditor internal constructor(private val values: DatabaseTransaction) {
    private fun read(key: String, tag: Int): ByteArray? {
        val value=values.get(key) ?: return null
        if(value.isEmpty() || value[0].toInt()!=tag)throw StorageTypeException("Setting $key has a different type")
        return value.copyOfRange(1,value.size)
    }
    private fun write(key: String, tag: Int, bytes: ByteArray) { if(bytes.size>=values.maximumValueBytes)throw com.mcal.io.IoLimitException("Setting exceeds value limit");values.put(key,byteArrayOf(tag.toByte())+bytes) }
    public fun string(key: String, default: String? = null): String? = read(key,1)?.let {
        try{it.decodeToString(throwOnInvalidSequence=true)}catch(error: CharacterCodingException){throw StorageCorruptionException("Invalid string setting")}
    } ?: default
    public fun boolean(key: String, default: Boolean = false): Boolean = read(key,2)?.let {
        if(it.size!=1 || it[0].toInt() !in 0..1)throw StorageCorruptionException("Invalid boolean setting");it[0].toInt()==1
    } ?: default
    public fun long(key: String, default: Long = 0): Long = read(key,3)?.let(::decodeLong) ?: default
    public fun double(key: String, default: Double = 0.0): Double = read(key,4)?.let { Double.fromBits(decodeLong(it)).also { value -> if(!value.isFinite())throw StorageCorruptionException("Invalid floating point setting") } } ?: default
    public fun bytes(key: String): ByteArray? = read(key,5)
    public fun putString(key: String, value: String) { if(value.length>=values.maximumValueBytes)throw com.mcal.io.IoLimitException("Setting exceeds value limit");write(key,1,value.encodeToByteArray(throwOnInvalidSequence=true)) }
    public fun putBoolean(key: String, value: Boolean) { write(key,2,byteArrayOf(if(value)1 else 0)) }
    public fun putLong(key: String, value: Long) { write(key,3,encodeLong(value)) }
    public fun putDouble(key: String, value: Double) { require(value.isFinite());write(key,4,encodeLong(value.toBits())) }
    public fun putBytes(key: String, value: ByteArray) { write(key,5,value) }
    public fun remove(key: String): Boolean = values.remove(key)
    public fun keys(): List<String> = values.keys()
}
internal fun encodeLong(value: Long): ByteArray = ByteArray(8){(value ushr(it*8)).toByte()}
internal fun decodeLong(value: ByteArray): Long {
    if(value.size!=8)throw StorageCorruptionException("Invalid integer setting")
    var result=0L;repeat(8){result=result or ((value[it].toLong() and 255) shl(it*8))};return result
}
