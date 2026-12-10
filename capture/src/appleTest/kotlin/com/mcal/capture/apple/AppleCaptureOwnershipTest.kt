@file:OptIn(AppleCaptureHostApi::class,kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.mcal.capture.apple

import com.mcal.capture.CaptureKind
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlin.test.*

class AppleCaptureOwnershipTest {
    @Test fun revocationHookWaitsForDeviceStopWithoutClosingItsOwnLease()=runTest {
        val state=MutableStateFlow(true);val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        var hook:(suspend()->Unit)?=null;var closes=0;var registrations=0
        val lease=object:AppleCaptureAudioLease {
            override val active:StateFlow<Boolean> = state
            override fun installInputShutdown(stopInput:suspend()->Unit):AutoCloseable {
                check(hook==null);hook=stopInput;registrations++
                return AutoCloseable { hook=null;registrations-- }
            }
            override suspend fun closeAndJoin(){closes++}
        }
        val registration=captureInputShutdown(lease){entered.complete(Unit);release.await()}
        state.value=false
        val revocation=launch { checkNotNull(hook).invoke() };runCurrent();entered.await()
        assertFalse(revocation.isCompleted);assertEquals(0,closes)
        revocation.cancel();runCurrent();assertFalse(revocation.isCompleted)
        release.complete(Unit);revocation.join();registration.close();lease.closeAndJoin()
        assertEquals(0,registrations);assertEquals(1,closes)
    }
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
            override fun installInputShutdown(stopInput:suspend()->Unit):AutoCloseable = AutoCloseable { }
        }
        capture=AppleCapture(this,{lease},CaptureKind.VOICE,true,"test:transfer",null,null,{},{})
        capture.start();runCurrent();capture.closeAndJoin()
        assertEquals(1,closes);assertNull(capture.frame.value)
    }
}
