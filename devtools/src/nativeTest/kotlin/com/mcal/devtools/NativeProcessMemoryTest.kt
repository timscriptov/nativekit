package com.mcal.devtools

import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class NativeProcessMemoryTest {
    @Test fun builtinSamplesOnlyThisProcessIncludingOffTheUiThread() = runTest {
        // The OS queries and their deadline both use the real worker dispatcher.
        val snapshots = withContext(Dispatchers.Default) {
            withTimeout(5000) { List(4) { async { List(4) { ProcessMemory.sample() } } }.awaitAll().flatten() }
        }
        assertEquals(16, snapshots.size)
        for (snapshot in snapshots) {
            assertNotEquals(ProcessMemorySource.BrowserPerformanceMemory, snapshot.source)
            assertTrue(assertNotNull(snapshot.residentBytes) > 0, "Own-process resident query must work on this runtime")
            assertEquals(ProcessMemoryAvailability.Available, snapshot.availability(ProcessMemoryMetric.ResidentBytes))
            assertNull(snapshot.javascriptHeapUsedBytes); assertNull(snapshot.javascriptHeapLimitBytes)
            when (snapshot.source) {
                ProcessMemorySource.ProcSelfStatm, ProcessMemorySource.AppleMachTaskBasicInfo -> {
                    assertTrue(assertNotNull(snapshot.virtualBytes) > 0)
                    assertNull(snapshot.privateCommittedBytes)
                    assertEquals(ProcessMemoryAvailability.Unsupported, snapshot.availability(ProcessMemoryMetric.PrivateCommittedBytes))
                }
                ProcessMemorySource.WindowsProcessMemoryInfo -> {
                    assertTrue(assertNotNull(snapshot.privateCommittedBytes) > 0)
                    assertNull(snapshot.virtualBytes)
                    assertEquals(ProcessMemoryAvailability.Unsupported, snapshot.availability(ProcessMemoryMetric.VirtualBytes))
                }
                ProcessMemorySource.BrowserPerformanceMemory -> fail("Native backend must use its current-process OS source")
            }
        }
    }
}
