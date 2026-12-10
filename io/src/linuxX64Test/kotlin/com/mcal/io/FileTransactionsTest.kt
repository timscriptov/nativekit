package com.mcal.io
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.*
class FileTransactionsTest {
    private suspend fun files()=FileSystem.applicationData("com.nativekit.io.tx.x"+Random.nextLong().toULong().toString(16))
    @Test fun leaseWaiterCancellationJoinsAndDoesNotReleaseItsOwner()=runTest {
        val files=files();val owned=files.exclusiveLease("owner.lock")
        val waiting=launch{files.exclusiveLease("owner.lock").close()};yield();waiting.cancelAndJoin()
        var entered=false;val next=launch{files.exclusiveLease("owner.lock").use{entered=true}}
        yield();assertFalse(entered);owned.close();next.join();assertTrue(entered)
    }
    @Test fun scopedNestedCrossNamespaceLeaseIsRejected()=runTest {
        val files=files();files.withExclusiveLease("one.lock") {
            assertFailsWith<IoReentryException>{files.withExclusiveLease("two.lock"){error("unreachable")}}
        }
        files.withExclusiveLease("one.lock"){}
    }
    @Test fun cancellationNeverPublishesPartialReplacement()=runTest {
        val files=files();val before=byteArrayOf(7,8,9);val after=ByteArray(2*1024*1024){42}
        files.atomicWrite("value",before)
        val writing=launch{files.atomicWrite("value",after)};yield();writing.cancelAndJoin()
        val result=files.openRead("value").use{it.source(closeUnderlying=false).use{source->source.readByteArray(after.size)}}
        assertTrue(result.contentEquals(before)||result.contentEquals(after))
        assertEquals(listOf("value"),files.list().map{it.name})
    }
}
