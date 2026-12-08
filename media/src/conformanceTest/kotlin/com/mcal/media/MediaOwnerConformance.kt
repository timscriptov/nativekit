package com.mcal.media

import com.mcal.lifecycle.*
import kotlinx.coroutines.*
import kotlin.test.*

@OptIn(MediaHostApi::class)
internal object MediaOwnerConformance {
    suspend fun lifecycleAndParentCancellationJoinPendingOpenAndSeek() = coroutineScope {
        for (cancelParent in listOf(false,true)) for (seek in listOf(false,true)) {
            val parent = CoroutineScope(currentCoroutineContext()+SupervisorJob(currentCoroutineContext()[Job]))
            val lifecycle = Lifecycle(LifecycleState.Resumed); val owner = MediaOwner(parent,lifecycle)
            val root = withContext(owner) { MediaRuntime.open() }; val source = MediaTestInput(mediaTestWave(500000))
            try {
                val decoder = if (seek) root.openAudio(source) else null
                val entered = CompletableDeferred<Unit>(); val finalizing = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
                source.reading.value = {
                    try { entered.complete(Unit); awaitCancellation() }
                    finally { withContext(NonCancellable) { finalizing.complete(Unit); release.await() } }
                }
                val pending = async { runCatching { if (decoder == null) root.openAudio(source) else decoder.seek(450000) } }
                entered.await()
                if (cancelParent) parent.cancel() else lifecycle.moveTo(LifecycleState.Destroyed)
                finalizing.await(); val closing = async { owner.closeAndJoin() }
                assertEquals(0,source.closed.value); assertEquals(1,source.active.value); assertFalse(closing.isCompleted)
                release.complete(Unit); closing.await(); assertTrue(pending.await().isFailure)
                assertEquals(1,source.closed.value); assertEquals(0,source.active.value); assertEquals(0,root.decoderCount)
                assertEquals(0,owner.runtimeCount); assertNull(root.owner)
                decoder?.let { assertEquals(MediaDecoderState.Closed,it.state.value) }
            } finally { owner.closeAndJoin(); parent.cancel(); parent.coroutineContext[Job]?.join() }
        }
        println("MEDIA_WINDOW_OWNER_CANCEL_DONE")
    }
    suspend fun realSourceCallbacksRejectSiblingAndOwnerReentry() = coroutineScope {
        val parent = CoroutineScope(currentCoroutineContext()+SupervisorJob(currentCoroutineContext()[Job]))
        val owner = MediaOwner(parent,Lifecycle(LifecycleState.Resumed))
        try {
            val root = owner.open(); val sibling = owner.open(); val source = MediaTestInput(mediaTestWave(64))
            source.reading.value = {
                assertEquals(MediaFailure.Busy,assertFailsWith<MediaException> { sibling.closeAndJoin() }.kind)
                assertEquals(MediaFailure.Busy,assertFailsWith<MediaException> { owner.closeAndJoin() }.kind)
                assertEquals(MediaFailure.Busy,assertFailsWith<MediaException> { openMediaRuntime() }.kind)
            }
            root.openAudio(source); root.closeAndJoin(); assertEquals(1,source.closed.value); assertEquals(1,owner.runtimeCount)
        } finally { owner.closeAndJoin(); parent.cancel(); parent.coroutineContext[Job]?.join() }
        println("MEDIA_WINDOW_OWNER_REENTRY_DONE")
    }
}
