@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, com.mcal.audio.AudioHostApi::class, MediaHostApi::class)
package com.mcal.media

import com.mcal.audio.AudioOwner
import com.mcal.audio.AudioException
import com.mcal.audio.AudioFailure
import com.mcal.audio.PcmFormat
import com.mcal.io.RandomAccessSource
import com.mcal.lifecycle.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

class MediaOwnerTest {
    private class Input : RandomAccessSource {
        var closed = 0
        var closing: suspend () -> Unit = {}
        override suspend fun size() = 4096L
        override suspend fun readAt(position: Long, destination: ByteArray, offset: Int, length: Int) = -1
        override suspend fun close() { closed++; closing() }
    }
    private class Factory : MediaFactory {
        override val bufferBytes = 65536
        var closed = 0
        var opening: suspend () -> Unit = {}
        var reading: suspend () -> Unit = {}
        var closing: suspend () -> Unit = {}
        override suspend fun openAudio(source: RandomAccessSource, options: MediaDecodeOptions): MediaDecoderDriver {
            opening()
            return object : MediaDecoderDriver {
                override val info = MediaAudioInfo(1u,PcmFormat(48000,1),"test","pcm","positioned:1",16,333333,0,1)
                override fun stop() {}
                override suspend fun read(destination: FloatArray, offsetFrames: Int, frames: Int): MediaAudioRead {
                    reading(); return MediaAudioRead(0,0,0,true)
                }
                override suspend fun seek(frame: Long): Long { reading(); return frame }
                override suspend fun closeAndJoin() {}
            }
        }
        override suspend fun closeAndJoin() { closed++; closing() }
    }
    private class Fixture(test: TestScope, limit: Int = 8) {
        val errors = mutableListOf<Throwable>()
        val dispatcher = StandardTestDispatcher(test.testScheduler)
        val parent = CoroutineScope(SupervisorJob(test.backgroundScope.coroutineContext[Job]) + dispatcher + CoroutineExceptionHandler { _,error -> errors += error })
        val lifecycle = Lifecycle(LifecycleState.Resumed)
        val factories = mutableListOf<Factory>()
        var preparing = 0
        var creating: suspend () -> Unit = {}
        var audio: AudioOwner? = null
        val owner = MediaOwner(parent,lifecycle,MediaOwnerOptions(limit),{ preparing++ },{ audio }) { options,owner,job ->
            creating()
            Factory().also { factories += it }.let { MediaRuntime(it,options,dispatcher,job,owner) }
        }
        suspend fun close() = withContext(NonCancellable) {
            runCatching { owner.closeAndJoin() }; parent.coroutineContext[Job]!!.cancelAndJoin()
        }
    }

    @Test fun lazyOwnerAndContextInheritanceRetireManuallyClosedRuntimes() = runTest {
        val f = Fixture(this,1)
        try {
            assertEquals(0,f.preparing); assertEquals(0,f.owner.runtimeCount)
            repeat(20) {
                val root = withContext(f.owner) { if (it % 2 == 0) openMediaRuntime() else MediaRuntime.open() }
                assertEquals(1,f.owner.runtimeCount)
                assertEquals(MediaFailure.Limit,assertFailsWith<MediaException> { f.owner.open() }.kind)
                root.closeAndJoin(); assertEquals(0,f.owner.runtimeCount); assertNull(root.owner)
            }
            f.owner.closeAndJoin(); assertEquals(20,f.preparing); assertTrue(f.factories.all { it.closed == 1 })
            assertEquals(MediaFailure.Closed,assertFailsWith<MediaException> { f.owner.open() }.kind)
        } finally { f.close() }
    }
    @Test fun parentCancellationJoinsActiveReadBeforeFactoryAndSourceClose() = runTest {
        val f = Fixture(this)
        try {
            val root = f.owner.open(); val input = Input(); val decoder = root.openAudio(input)
            val entered = CompletableDeferred<Unit>(); val finishing = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            f.factories.single().reading = {
                try { entered.complete(Unit); awaitCancellation() }
                finally { withContext(NonCancellable) { finishing.complete(Unit); release.await() } }
            }
            val reading = async { runCatching { decoder.read(FloatArray(1)) } }; entered.await()
            f.parent.cancel(); finishing.await()
            val closing = async { f.owner.closeAndJoin() }; runCurrent()
            assertFalse(closing.isCompleted); assertEquals(0,input.closed); assertEquals(0,f.factories.single().closed)
            assertEquals(MediaFailure.Closed,assertFailsWith<MediaException> { root.openAudio(Input()) }.kind)
            release.complete(Unit); closing.await(); assertTrue(reading.await().isFailure)
            assertEquals(1,input.closed); assertEquals(1,f.factories.single().closed); assertEquals(0,f.owner.runtimeCount)
            assertEquals(MediaDecoderState.Closed,decoder.state.value); assertTrue(f.errors.isEmpty())
        } finally { f.close() }
    }
    @Test fun destroyedOwnerJoinsPendingSourceOpenEvenFromAnIndependentCaller() = runTest {
        val f = Fixture(this)
        try {
            val root = f.owner.open(); val input = Input()
            val entered = CompletableDeferred<Unit>(); val finishing = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            f.factories.single().opening = {
                try { entered.complete(Unit); awaitCancellation() }
                finally { withContext(NonCancellable) { finishing.complete(Unit); release.await() } }
            }
            val pending = async { runCatching { root.openAudio(input) } }; entered.await()
            f.lifecycle.moveTo(LifecycleState.Destroyed); finishing.await()
            val closing = async { f.owner.closeAndJoin() }; runCurrent()
            assertFalse(closing.isCompleted); assertEquals(0,input.closed)
            release.complete(Unit); closing.await(); assertTrue(pending.await().isFailure)
            assertEquals(1,input.closed); assertEquals(0,root.decoderCount); assertEquals(0,f.owner.runtimeCount)
        } finally { f.close() }
    }
    @Test fun lateDriverCreationIsDisposedBeforeOwnerCloseCompletes() = runTest {
        val f = Fixture(this,1)
        try {
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            f.creating = { withContext(NonCancellable) { entered.complete(Unit); release.await() } }
            val pending = async { runCatching { f.owner.open() } }; entered.await()
            assertEquals(1,f.owner.runtimeCount)
            assertEquals(MediaFailure.Limit,assertFailsWith<MediaException> { f.owner.open() }.kind)
            val closing = async { f.owner.closeAndJoin() }; runCurrent(); assertFalse(closing.isCompleted)
            release.complete(Unit); closing.await(); assertTrue(pending.await().isFailure)
            assertEquals(1,f.factories.single().closed); assertEquals(0,f.owner.runtimeCount)
        } finally { f.close() }
    }
    @Test fun callerCancellationKeepsCreationLeaseUntilLateDriverDisposal() = runTest {
        val f = Fixture(this,1)
        try {
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            f.creating = { withContext(NonCancellable) { entered.complete(Unit); release.await() } }
            val pending = launch { f.owner.open() }; entered.await(); pending.cancel(); runCurrent()
            assertFalse(pending.isCompleted); assertEquals(1,f.owner.runtimeCount)
            assertEquals(MediaFailure.Limit,assertFailsWith<MediaException> { f.owner.open() }.kind)
            release.complete(Unit); pending.join(); assertEquals(0,f.owner.runtimeCount); assertEquals(1,f.factories.single().closed)
            f.creating = {}; val next = f.owner.open(); next.closeAndJoin(); assertEquals(0,f.owner.runtimeCount)
        } finally { f.close() }
    }
    @Test fun failedCreationReturnsQuotaAndBackgroundingPreservesDecoder() = runTest {
        val f = Fixture(this,1)
        try {
            val failure = IllegalStateException("missing driver"); f.creating = { throw failure }
            assertSame(failure,assertFailsWith<IllegalStateException> { f.owner.open() }); assertEquals(0,f.owner.runtimeCount)
            f.creating = {}; val root = f.owner.open(); val input = Input(); val decoder = root.openAudio(input)
            f.lifecycle.moveTo(LifecycleState.Created); runCurrent()
            assertEquals(0,input.closed); assertEquals(1L,decoder.seek(1)); assertEquals(1,f.owner.runtimeCount)
            f.lifecycle.moveTo(LifecycleState.Resumed); assertTrue(decoder.read(FloatArray(1)).end)
        } finally { f.close() }
    }
    @Test fun creationCannotRecursivelyOpenOrCloseItsOwner() = runTest {
        val f = Fixture(this)
        try {
            f.creating = {
                assertEquals(MediaFailure.Busy,assertFailsWith<MediaException> { f.owner.open() }.kind)
                coroutineScope { async { assertEquals(MediaFailure.Busy,assertFailsWith<MediaException> { f.owner.closeAndJoin() }.kind) }.await() }
            }
            f.owner.open().closeAndJoin(); assertEquals(0,f.owner.runtimeCount)
        } finally { f.close() }
    }
    @Test fun sourceCallbacksCannotReenterTheOwnerOrAnySiblingRuntime() = runTest {
        val f = Fixture(this)
        try {
            val root = f.owner.open(); val sibling = f.owner.open(); val input = Input()
            suspend fun reject() {
                assertEquals(MediaFailure.Busy,assertFailsWith<MediaException> { f.owner.closeAndJoin() }.kind)
                assertEquals(MediaFailure.Busy,assertFailsWith<MediaException> { openMediaRuntime() }.kind)
                assertEquals(MediaFailure.Busy,assertFailsWith<MediaException> { sibling.closeAndJoin() }.kind)
            }
            f.factories.first().opening = { reject() }
            input.closing = { reject() }
            root.openAudio(input); root.closeAndJoin(); assertEquals(1,input.closed)
            assertEquals(1,f.owner.runtimeCount); sibling.closeAndJoin(); assertEquals(0,f.owner.runtimeCount)
        } finally { f.close() }
    }
    @Test fun inheritedCallbackTokenExpiresWhenTheCallbackReturns() = runTest {
        val f = Fixture(this)
        try {
            val root = f.owner.open(); val release = CompletableDeferred<Unit>(); var later: Deferred<MediaRuntime>? = null
            f.factories.first().opening = {
                later = CoroutineScope(currentCoroutineContext().minusKey(Job) + backgroundScope.coroutineContext[Job]!!).async {
                    release.await(); f.owner.open()
                }
            }
            root.openAudio(Input()); release.complete(Unit)
            val other = checkNotNull(later).await(); assertEquals(2,f.owner.runtimeCount); other.closeAndJoin()
        } finally { f.close() }
    }
    @Test fun concurrentCloseSharesSourceFailureButDisposesEveryRuntime() = runTest {
        val f = Fixture(this)
        try {
            val root = f.owner.open(); val other = f.owner.open(); val input = Input(); root.openAudio(input)
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>(); val failure = IllegalStateException("source close failed")
            input.closing = { entered.complete(Unit); release.await(); throw failure }
            val first = async { runCatching { f.owner.closeAndJoin() } }; entered.await()
            val second = async { runCatching { f.owner.closeAndJoin() } }; runCurrent()
            assertFalse(first.isCompleted); assertFalse(second.isCompleted)
            release.complete(Unit); assertSame(failure,first.await().exceptionOrNull()); assertSame(failure,second.await().exceptionOrNull())
            assertEquals(0,f.owner.runtimeCount); assertNull(root.owner); assertNull(other.owner)
            assertTrue(f.factories.all { it.closed == 1 }); assertEquals(1,input.closed)
        } finally { f.close() }
    }
    @Test fun audioTeardownWaitsForMediaAndRejectsCallbackReentryBeforeMutation() = runTest {
        val f = Fixture(this)
        var audioFinished = false
        val audio = AudioOwner(f.parent,f.lifecycle,beforeClose={ f.owner.closeAndJoin(); audioFinished = true },checkCanClose=f.owner::checkCloseAllowed)
        f.audio = audio
        try {
            val root = f.owner.open(); assertSame(audio,f.owner.inheritedAudio())
            val input = Input(); root.openAudio(input)
            val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
            input.closing = {
                assertEquals(MediaFailure.Busy,assertFailsWith<MediaException> { audio.closeAndJoin() }.kind)
                entered.complete(Unit); release.await()
            }
            val closing = async { audio.closeAndJoin() }; entered.await(); runCurrent()
            assertFalse(closing.isCompleted); assertFalse(audioFinished)
            release.complete(Unit); closing.await(); assertTrue(audioFinished); assertEquals(0,f.owner.runtimeCount)
            assertNull(f.owner.inheritedAudio())
        } finally { runCatching { audio.closeAndJoin() }; f.close() }
    }
    @Test fun mediaCleanupFailureStillClosesAudioAndEveryRuntime() = runTest {
        val f = Fixture(this)
        val audio = AudioOwner(f.parent,f.lifecycle,beforeClose=f.owner::closeAndJoin,checkCanClose=f.owner::checkCloseAllowed)
        try {
            val root=f.owner.open(); val input=Input(); root.openAudio(input)
            val failure=IllegalStateException("source cleanup failed"); input.closing={ throw failure }
            assertSame(failure,assertFailsWith<IllegalStateException> { audio.closeAndJoin() })
            assertSame(failure,assertFailsWith<IllegalStateException> { audio.closeAndJoin() })
            assertEquals(AudioFailure.Closed,assertFailsWith<AudioException> { audio.open() }.kind)
            assertEquals(1,input.closed); assertEquals(1,f.factories.single().closed); assertEquals(0,f.owner.runtimeCount)
        } finally { runCatching { audio.closeAndJoin() }; f.close() }
    }
}
