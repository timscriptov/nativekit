package com.mcal.image

import com.mcal.assets.AssetBytes
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ImageSequenceTest {
    @Test fun closeJoinsActiveDecodeAndRemainsIdempotent() = runTest {
        val entered = CompletableDeferred<Unit>(); val finish = CompletableDeferred<Unit>(); var closed = 0
        val driver = object : ImageDriver {
            override val info = ImageInfo(1, 1, false, ImageFormat.Png)
            override suspend fun next(): ImageFrame { entered.complete(Unit); finish.await(); return ImageFrame(byteArrayOf(1, 2, 3, 4), 0) }
            override suspend fun close() { closed++ }
        }
        val sequence = ImageSequence(driver)
        val frame = async { sequence.nextFrame() }; entered.await()
        val close = async { sequence.closeAndJoin() }; runCurrent()
        assertFalse(close.isCompleted)
        finish.complete(Unit)
        val first = checkNotNull(frame.await()); close.await()
        val bytes = first.rgba(); bytes[0] = 9
        assertContentEquals(byteArrayOf(1, 2, 3, 4), first.rgba())
        sequence.closeAndJoin(); assertEquals(1, closed)
        assertFailsWith<IllegalStateException> { sequence.nextFrame() }
    }
    @Test fun closeFailureRemainsObservable() = runTest {
        val sequence = ImageSequence(object : ImageDriver {
            override val info = ImageInfo(1, 1, false, ImageFormat.Png)
            override suspend fun next(): ImageFrame? = null
            override suspend fun close() { error("cleanup") }
        })
        assertFailsWith<IllegalStateException> { sequence.closeAndJoin() }
        assertFailsWith<IllegalStateException> { sequence.closeAndJoin() }
    }
    @Test fun poolEnforcesReservationsAndJoinsLeases() = runTest {
        val limits = ImageLimits(maxEncodedBytes = 16, maxDecodeBytes = 100, maxDimension = 1, maxFrames = 1)
        var closed = 0
        val pool = ImagePool(this, maximumReservedBytes = 210, maximumSequences = 1)
        pool.opener = { _, _ -> ImageSequence(object : ImageDriver {
            override val info = ImageInfo(1, 1, false, ImageFormat.Png)
            override suspend fun next(): ImageFrame? = null
            override suspend fun close() { closed++ }
        }) }
        val lease = pool.open(AssetBytes(byteArrayOf(1)), limits)
        assertFailsWith<IllegalStateException> { pool.open(AssetBytes(byteArrayOf(1)), limits) }
        lease.closeAndJoin()
        pool.open(AssetBytes(byteArrayOf(1)), limits)
        pool.closeAndJoin()
        assertEquals(2, closed)
    }
    @Test fun cancelledOpenJoinsLateDecoderCleanup() = runTest {
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); var closed = 0
        val pool = ImagePool(this, maximumReservedBytes = 210, maximumSequences = 1)
        pool.opener = { _, _ ->
            entered.complete(Unit)
            withContext(NonCancellable) { release.await() }
            ImageSequence(object : ImageDriver {
                override val info = ImageInfo(1, 1, false, ImageFormat.Png)
                override suspend fun next(): ImageFrame? = null
                override suspend fun close() { closed++ }
            })
        }
        val limits = ImageLimits(maxEncodedBytes = 16, maxDecodeBytes = 100, maxDimension = 1, maxFrames = 1)
        val request = async { pool.open(AssetBytes(byteArrayOf(1)), limits) }
        entered.await(); request.cancel(); runCurrent()
        assertFalse(request.isCompleted)
        release.complete(Unit); request.join()
        assertEquals(1, closed)
        pool.closeAndJoin()
    }
    @Test fun resetCancellationAndCloseJoinTheSameDriverGate()=runTest {
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();var reset=0;var closed=0
        val sequence=ImageSequence(object:ImageDriver {
            override val info=ImageInfo(1,1,false,ImageFormat.Png)
            override suspend fun next():ImageFrame?=null
            override suspend fun reset(){entered.complete(Unit);withContext(NonCancellable){release.await()};reset++}
            override suspend fun close(){closed++}
        })
        val resetting=launch{sequence.reset()};entered.await();resetting.cancel();val closing=async{sequence.closeAndJoin()};runCurrent();assertFalse(closing.isCompleted)
        release.complete(Unit);resetting.join();closing.await();assertEquals(1,reset);assertEquals(1,closed);assertTrue(resetting.isCancelled)
        assertFailsWith<IllegalStateException>{sequence.reset()}
    }
    @Test fun absentResetIsTypedAndDoesNotPretendItWorked()=runTest {
        val sequence=ImageSequence(object:ImageDriver{override val info=ImageInfo(1,1,false,ImageFormat.Png);override suspend fun next():ImageFrame?=null;override suspend fun close(){}})
        assertFailsWith<ImageResetUnsupportedException>{sequence.reset()};assertNull(sequence.nextFrame());sequence.closeAndJoin()
    }

}
