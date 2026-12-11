package com.mcal.storage

import com.mcal.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.*

/** Opt-in real backend gate: storageRuntimeTests=true. Runs actual app storage, no app adapters. */
class StorageRuntimeTest {
    private fun app()="com.nativekit.storage.test.x"+Random.nextLong().toULong().toString(16)
    @Test fun overlappingOwnersReloadCommittedStateAndRollbackCancellation()=runTest {
        val application=app();val one=KeyValueDatabase.open(application);val two=KeyValueDatabase.open(application)
        try {
            coroutineScope { List(8){index->launch{val writer=if(index%2==0)one else two;repeat(8){writer.transaction{val count=get("counter")?.let(::decodeLong) ?: 0;yield();put("counter",encodeLong(count+1))}}}}.joinAll() }
            assertEquals(64L,decodeLong(checkNotNull(two.get("counter"))))
            val entered=CompletableDeferred<Unit>();val aborted=launch { two.transaction { put("counter",encodeLong(-1));entered.complete(Unit);awaitCancellation() } }
            entered.await();aborted.cancelAndJoin();assertEquals(64L,decodeLong(checkNotNull(one.get("counter"))))
            two.close();val reopened=KeyValueDatabase.open(application);try{assertEquals(64L,decodeLong(checkNotNull(reopened.get("counter"))))}finally{reopened.close()}
        }finally{one.close();two.close()}
    }
    @Test fun trueCrossOwnerOverlapSerializesAndScopedReentryFails()=runTest {
        val application=app();val one=KeyValueDatabase.open(application,"one");val same=KeyValueDatabase.open(application,"one");val other=KeyValueDatabase.open(application,"other")
        try {
            val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();var secondEntered=false
            val first=launch{one.transaction{entered.complete(Unit);release.await();put("value",byteArrayOf(42))}}
            entered.await();val second=launch{same.transaction{secondEntered=true;assertContentEquals(byteArrayOf(42),get("value"))}}
            yield();assertFalse(secondEntered);release.complete(Unit);first.join();second.join()
            one.transaction{assertFailsWith<StorageReentryException>{other.get("nested")};assertFailsWith<StorageReentryException>{one.close()}}
        }finally{one.close();same.close();other.close()}
    }
    @Test fun tornNewestGenerationRecoversPreviousAndBothInvalidFail()=runTest {
        val application=app();val files=FileSystem.applicationData(application);val db=KeyValueDatabase.open(files,"recovery")
        db.put("value",byteArrayOf(1));db.put("value",byteArrayOf(2));db.close()
        files.atomicWrite("databases/recovery/snapshot-0.nkdb",byteArrayOf(78,75))
        val recovered=KeyValueDatabase.open(files,"recovery");assertContentEquals(byteArrayOf(1),recovered.get("value"));recovered.close()
        files.atomicWrite("databases/recovery/snapshot-1.nkdb",byteArrayOf(78,75))
        assertFailsWith<StorageCorruptionException>{KeyValueDatabase.open(files,"recovery")}
    }
    @Test fun settingsAreTypedAndEditRollbackIsAtomic()=runTest {
        val database=KeyValueDatabase.open(app(),"settings");val settings=Settings(database)
        try{settings.edit{putString("name","NativeKit");putBoolean("enabled",true);putLong("count",9)}
            assertEquals("NativeKit",settings.string("name"));assertTrue(settings.boolean("enabled"));assertEquals(9L,settings.long("count"))
            assertFailsWith<StorageTypeException>{settings.long("name")}
            assertFailsWith<IllegalStateException>{settings.edit{putLong("count",10);error("rollback")}}
            assertEquals(9L,settings.long("count"))
        }finally{settings.close()}
    }
    @Test fun cacheReopensPersistsMetadataAndHonorsByteAndEntryLimits()=runTest {
        val application=app();val limits=CacheLimits(entries=1,blobBytes=4,totalBytes=4)
        val now=kotlin.time.Clock.System.now().toEpochMilliseconds()
        val first=OfflineCache.open(application,limits=limits);first.put("one",byteArrayOf(1,2,3),CacheMetadata(expiresAtMillis=now+3_600_000),nowMillis=now);first.close()
        val reopened=OfflineCache.open(application,limits=limits)
        try {assertContentEquals(byteArrayOf(1,2,3),reopened.get("one",nowMillis=now+10)?.bytes)
            reopened.put("two",byteArrayOf(4,5),nowMillis=now+20);assertNull(reopened.get("one",nowMillis=now+21));assertContentEquals(byteArrayOf(4,5),reopened.get("two",nowMillis=now+21)?.bytes)
            assertFailsWith<IoLimitException>{reopened.put("large",ByteArray(5))}
        }finally{reopened.close()}
    }
    @Test fun evictionRemovesSeveralOldEntriesAndKeepsTheMostRecentlyReadBlob()=runTest {
        val application=app();val limits=CacheLimits(entries=4,blobBytes=6,totalBytes=8)
        val cache=OfflineCache.open(application,limits=limits)
        try {
            cache.put("a",byteArrayOf(1,2),nowMillis=1)
            cache.put("b",byteArrayOf(3,4),nowMillis=2)
            cache.put("c",byteArrayOf(5,6),nowMillis=3)
            assertContentEquals(byteArrayOf(1,2),cache.get("a",nowMillis=4)?.bytes)
            cache.put("large",ByteArray(6){7},nowMillis=5)
            assertNull(cache.get("b",nowMillis=6));assertNull(cache.get("c",nowMillis=6))
            assertContentEquals(byteArrayOf(1,2),cache.get("a",nowMillis=6)?.bytes)
            assertContentEquals(ByteArray(6){7},cache.get("large",nowMillis=6)?.bytes)
        } finally { cache.close() }
        val reopened=OfflineCache.open(application,limits=limits)
        try { assertContentEquals(ByteArray(6){7},reopened.get("large",nowMillis=7)?.bytes);assertNull(reopened.get("b",nowMillis=7)) }
        finally { reopened.close() }
    }
    @Test fun closeCancelsAndJoinsTransactionAndBorrowedCacheInput()=runTest {
        val database=KeyValueDatabase.open(app());val entered=CompletableDeferred<Unit>();val stopped=CompletableDeferred<Unit>()
        val writing=launch{database.transaction{put("uncommitted",byteArrayOf(1));entered.complete(Unit);try{awaitCancellation()}finally{stopped.complete(Unit)}}}
        entered.await();database.close();assertTrue(stopped.isCompleted);writing.join();assertTrue(writing.isCancelled)
        val cache=OfflineCache.open(app());val reading=CompletableDeferred<Unit>();val readStopped=CompletableDeferred<Unit>();var sourceClosed=false
        val source=object:Source {
            override suspend fun read(destination:ByteArray,offset:Int,length:Int):Int {reading.complete(Unit);try{awaitCancellation()}finally{readStopped.complete(Unit)}}
            override suspend fun close(){sourceClosed=true}
        }
        val caching=launch{cache.put("pending",source)};reading.await();cache.close();caching.join()
        assertTrue(readStopped.isCompleted);assertTrue(caching.isCancelled);assertFalse(sourceClosed)
    }

}
