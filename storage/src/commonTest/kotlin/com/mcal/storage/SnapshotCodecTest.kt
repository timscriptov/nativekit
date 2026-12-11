package com.mcal.storage
import kotlin.test.*
class SnapshotCodecTest {
    private val limits=StorageLimits(keys=8,keyBytes=32,valueBytes=128,snapshotBytes=1024)
    @Test fun independentEmptyGoldenRecord() {
        val expected=byteArrayOf(78,75,68,66,48,48,48,49,0,0,0,0,0,0,0,0,0,0,0,0,-127,-63,-13,-80)
        // Header/revision/count and CRC32 are an independent fixed wire fixture.
        val encoded=SnapshotCodec.encode(Snapshot(0,linkedMapOf()),limits)
        assertContentEquals(expected,encoded)
        assertEquals(0,SnapshotCodec.decode(encoded,limits).records.size)
    }
    @Test fun unicodeAndBinaryRoundTripOwnTheirBytes() {
        val value=byteArrayOf(0,-1,42);val encoded=SnapshotCodec.encode(Snapshot(5,linkedMapOf("ключ" to value)),limits)
        value.fill(7);val decoded=SnapshotCodec.decode(encoded,limits);encoded.fill(0)
        assertEquals(5L,decoded.revision);assertContentEquals(byteArrayOf(0,-1,42),decoded.records.getValue("ключ"))
    }
    @Test fun everySingleByteMutationIsRejected() {
        val encoded=SnapshotCodec.encode(Snapshot(7,linkedMapOf("key" to byteArrayOf(1,2,3))),limits)
        encoded.indices.forEach { index -> val broken=encoded.copyOf();broken[index]=(broken[index].toInt() xor 1).toByte();assertFailsWith<StorageCorruptionException>{SnapshotCodec.decode(broken,limits)} }
    }
    @Test fun everyTruncationIsRejectedWithoutAllocatingDeclaredSizes() {
        val encoded=SnapshotCodec.encode(Snapshot(7,linkedMapOf("key" to byteArrayOf(1,2,3))),limits)
        for(size in 0 until encoded.size)assertFailsWith<StorageCorruptionException>{SnapshotCodec.decode(encoded.copyOf(size),limits)}
        val huge=encoded.copyOf();repeat(4){huge[20+it]=(-1).toByte()};assertFailsWith<StorageCorruptionException>{SnapshotCodec.decode(huge,limits)}
    }
    @Test fun transactionCopiesAndInvalidatesAfterReturn() {
        val tx=DatabaseTransaction(linkedMapOf(),limits);val bytes=byteArrayOf(1,2);tx.put("key",bytes);bytes[0]=9
        tx.get("key")!![0]=8;assertContentEquals(byteArrayOf(1,2),tx.get("key"))
        assertEquals(listOf("key"),tx.finish()!!.keys.toList());assertFailsWith<IllegalStateException>{tx.get("key")}
    }
    @Test fun aggregateBoundsFailBeforeMutatingPrivateState() {
        val tx=DatabaseTransaction(linkedMapOf(),StorageLimits(keys=1,keyBytes=16,valueBytes=32,snapshotBytes=64))
        tx.put("first",byteArrayOf(1));assertFails{tx.put("second",byteArrayOf(2))};assertNull(tx.get("second"));assertContentEquals(byteArrayOf(1),tx.get("first"))
    }
    @Test fun cacheRecordRejectsTraversalAndMalformedMetadata() {
        assertFailsWith<StorageCorruptionException>{CacheRecord.decode(CacheRecord("../outside",1,0,CacheMetadata()).encode())}
        val valid=CacheRecord("blob-a-b",3,123,CacheMetadata(456,"text/plain","etag"));assertEquals(valid,CacheRecord.decode(valid.encode()))
    }
}
