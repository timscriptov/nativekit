@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.mcal.audio

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlin.test.*

class AudioSessionTest {
    private class Driver : DefaultAudioSessionDriver() {
        override val capabilities = AudioSessionCapabilities(false, false, true, true)
        private val permission = MutableStateFlow(AudioMicrophonePermission.Unknown)
        override val microphonePermission = permission.asStateFlow()
        var requests = 0
        var closed = false
        var waiting: CompletableDeferred<Unit>? = null
        override suspend fun requestMicrophonePermission(): AudioMicrophonePermission {
            requests++; waiting?.await(); permission.value = AudioMicrophonePermission.Granted
            return permission.value
        }
        override suspend fun close() { closed = true }
    }
    @Test fun playbackDoesNotRequestMicrophoneAndDeactivateJoinsStreams() = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
        val driver = Driver(); var stopped = 0
        val session = SdkAudioSession(scope, { stopped++ }) { driver }
        session.open(false) { }
        assertEquals(0, driver.requests)
        assertEquals(AudioSessionState.Active, session.state.value)
        session.open(true) { }
        assertEquals(1, driver.requests)
        session.deactivate(); assertEquals(1, stopped)
        assertEquals(AudioSessionState.Inactive, session.state.value)
        session.closeAndJoin(); session.closeAndJoin()
        assertEquals(AudioSessionState.Closed, session.state.value); assertTrue(driver.closed)
        scope.cancel()
    }
    @Test fun pendingMicrophonePermissionDoesNotBlockPlayback() = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
        val driver = Driver().also { it.waiting = CompletableDeferred() }
        val session = SdkAudioSession(scope, {}) { driver }
        val input = scope.async { session.open(true) {} }
        runCurrent(); assertFalse(input.isCompleted)
        session.open(false) {}
        assertEquals(AudioSessionState.Active, session.state.value)
        assertFalse(input.isCompleted)
        input.cancelAndJoin(); session.closeAndJoin(); scope.cancel()
    }
    @Test fun explicitRecoveryWaitsForInterruptedStreamsToClose() = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
        val stopped = CompletableDeferred<Unit>(); val permit = CompletableDeferred<Unit>()
        lateinit var notify: (AudioSessionState) -> Unit
        var firstStop = true
        val session = SdkAudioSession(scope, {
            if (firstStop) { firstStop = false; stopped.complete(Unit); permit.await() }
        }) { changed -> notify = changed; Driver() }
        session.open(false) {}
        notify(AudioSessionState.Interrupted(false)); runCurrent(); stopped.await()
        val recovery = async { session.activate() }
        runCurrent(); assertFalse(recovery.isCompleted)
        permit.complete(Unit); recovery.await()
        assertEquals(AudioSessionState.Active, session.state.value)
        session.closeAndJoin(); scope.cancel()
    }
    @Test fun directSessionCloseCancelsItsPermissionOperation() = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
        val driver = Driver().also { it.waiting = CompletableDeferred() }
        val session = SdkAudioSession(scope, {}) { driver }
        val permission = async { session.requestMicrophonePermission() }
        runCurrent(); assertFalse(permission.isCompleted)
        session.closeAndJoin()
        assertFailsWith<CancellationException> { permission.await() }
        assertEquals(AudioSessionState.Closed, session.state.value)
        assertTrue(driver.closed); scope.cancel()
    }
    @Test fun runtimeCancellationReleasesPendingPermissionBeforeSessionClose() = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
        val driver = Driver().also { it.waiting = CompletableDeferred() }
        val session = SdkAudioSession(scope, {}) { driver }
        val request = async { session.requestMicrophonePermission() }
        runCurrent(); assertFalse(request.isCompleted)
        scope.cancel(); scope.coroutineContext[Job]?.join()
        assertFailsWith<CancellationException> { request.await() }
        session.closeAndJoin(); assertTrue(driver.closed)
    }
}
