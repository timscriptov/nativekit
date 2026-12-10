@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.mcal.audio

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

class AudioDeviceMonitorTest {
    @Test fun coalescesRefreshGenerationsAndPublishesTerminalClose() = runTest {
        var generation = 0L
        var devices = emptyList<AudioDevice>()
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
        val monitor = AudioDeviceMonitor(scope) { AudioDeviceCatalog(++generation, "test", devices, false) }
        monitor.start(); runCurrent()
        assertEquals(1L, monitor.catalog.value?.generation)
        advanceTimeBy(1000); runCurrent()
        assertEquals(1L, monitor.catalog.value?.generation)
        devices = listOf(AudioDevice("speaker", "Speaker", false, true, false, true))
        advanceTimeBy(1000); runCurrent()
        assertEquals(devices, monitor.catalog.value?.devices)
        monitor.close(); scope.cancel(); runCurrent()
        assertEquals(AudioDeviceEvent.Closed, monitor.events.replayCache.last())
        monitor.publish(AudioDeviceCatalog(100, "ignored", emptyList(), false))
        assertEquals(devices, monitor.catalog.value?.devices)
    }
}
