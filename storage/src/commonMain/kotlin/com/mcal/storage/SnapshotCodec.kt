package com.mcal.storage

internal data class Snapshot(val revision: Long, val records: LinkedHashMap<String,ByteArray>)
internal object SnapshotCodec {
    private val magic = "NKDB0001".encodeToByteArray()
    fun encode(snapshot: Snapshot, limits: StorageLimits): ByteArray {
        val size=24L+snapshot.records.entries.sumOf{8L+it.key.encodeToByteArray().size+it.value.size}
        require(size<=limits.snapshotBytes && snapshot.records.size<=limits.keys && snapshot.revision>=0)
        val out=ByteArray(size.toInt());magic.copyInto(out);var offset=8
        fun int(value: Int){repeat(4){out[offset++]=(value ushr (it*8)).toByte()}}
        repeat(8){out[offset++]=(snapshot.revision ushr(it*8)).toByte()};int(snapshot.records.size)
        snapshot.records.keys.sorted().forEach{key->
            val value=snapshot.records.getValue(key)
            val name=key.encodeToByteArray(throwOnInvalidSequence=true); require(name.size in 1..limits.keyBytes && value.size<=limits.valueBytes)
            int(name.size);int(value.size);name.copyInto(out,offset);offset+=name.size;value.copyInto(out,offset);offset+=value.size
        }
        int(crc(out,offset));return out
    }
    fun decode(bytes: ByteArray, limits: StorageLimits): Snapshot {
        fun corrupt(): Nothing = throw StorageCorruptionException("Invalid or truncated database snapshot")
        if(bytes.size>limits.snapshotBytes)throw com.mcal.io.IoLimitException("Snapshot exceeds configured limit")
        if(bytes.size<24 || !bytes.copyOfRange(0,8).contentEquals(magic))corrupt()
        var storedCrc=0;repeat(4){storedCrc=storedCrc or ((bytes[bytes.size-4+it].toInt() and 255) shl(it*8))}
        if(storedCrc!=crc(bytes,bytes.size-4))corrupt()
        var offset=8
        fun int(): Int {if(offset>bytes.size-4)corrupt();var value=0;repeat(4){value=value or ((bytes[offset++].toInt() and 255) shl(it*8))};return value}
        var revision=0L;repeat(8){revision=revision or ((bytes[offset++].toLong() and 255) shl(it*8))}
        val count=int();if(revision<0 || count<0 || count>(bytes.size-24)/9)corrupt()
        if(count>limits.keys)throw com.mcal.io.IoLimitException("Snapshot exceeds configured key limit")
        val records=linkedMapOf<String,ByteArray>()
        repeat(count){
            val nameSize=int();val valueSize=int()
            if(nameSize<1 || valueSize<0 || nameSize.toLong()+valueSize>bytes.size-offset-4)corrupt()
            if(nameSize>limits.keyBytes || valueSize>limits.valueBytes)throw com.mcal.io.IoLimitException("Snapshot exceeds configured key/value limits")
            val name=try{bytes.decodeToString(offset,offset+nameSize,throwOnInvalidSequence=true)}catch(error: CharacterCodingException){corrupt()};offset+=nameSize
            if('\u0000' in name || records.containsKey(name))corrupt()
            records[name]=bytes.copyOfRange(offset,offset+valueSize);offset+=valueSize
        }
        if(offset!=bytes.size-4)corrupt();if(int()!=storedCrc)corrupt()
        return Snapshot(revision,records)
    }
    private fun crc(bytes: ByteArray, size: Int): Int {
        var value=-1
        for(index in 0 until size){value=value xor (bytes[index].toInt() and 255);repeat(8){value=(value ushr 1) xor (if(value and 1 != 0)0xedb88320.toInt() else 0)}}
        return value.inv()
    }
}
