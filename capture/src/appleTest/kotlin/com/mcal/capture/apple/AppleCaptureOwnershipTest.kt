@file:OptIn(AppleCaptureHostApi::class,kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.mcal.capture.apple

import com.mcal.capture.CaptureKind
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlin.test.*

class AppleCaptureOwnershipTest {
    @Test fun queuedAudioAcquisitionIsCancelledAndJoinedBeforeCloseReturns()=runTest {
        var cancelled=0;var released=0
        val entered=CompletableDeferred<Unit>()
        val capture=AppleCapture(this,{
            entered.complete(Unit)
            try{awaitCancellation()}finally{cancelled++}
        },CaptureKind.VOICE,true,"test:queued",null,null,{},{released++})
        capture.start();runCurrent();entered.await()
        capture.closeAndJoin();capture.closeAndJoin()
        assertEquals(1,cancelled);assertEquals(1,released);assertNull(capture.frame.value)
    }
    @Test fun cancellationDuringLeaseTransferStillClosesTheReturnedBorrow()=runTest {
        var closes=0
        lateinit var capture:AppleCapture
        val state=MutableStateFlow(true)
        val lease=object:AppleCaptureAudioLease {
            override val active:StateFlow<Boolean> = object:StateFlow<Boolean> by state {
                override val value:Boolean get(){capture.cancel();return true}
            }
            override suspend fun closeAndJoin(){closes++;state.value=false}
        }
        capture=AppleCapture(this,{lease},CaptureKind.VOICE,true,"test:transfer",null,null,{},{})
        capture.start();runCurrent();capture.closeAndJoin()
        assertEquals(1,closes);assertNull(capture.frame.value)
    }
}
