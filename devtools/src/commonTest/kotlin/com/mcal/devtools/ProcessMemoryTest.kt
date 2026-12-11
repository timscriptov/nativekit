package com.mcal.devtools

import kotlin.test.*

class ProcessMemoryTest {
    @Test fun procSnapshotUsesCurrentResidentAndVirtualPagesWithExplicitCapabilities() {
        // Distinct resident/shared/data fields catch swapped fields and unrelated counter reuse.
        val snapshot = procMemorySnapshot("100 7 3 2 0 5 0\n", 4096)
        assertEquals(ProcessMemorySource.ProcSelfStatm, snapshot.source)
        assertEquals(28_672L, snapshot.residentBytes)
        assertEquals(409_600L, snapshot.virtualBytes)
        assertNull(snapshot.privateCommittedBytes); assertNull(snapshot.javascriptHeapUsedBytes); assertNull(snapshot.javascriptHeapLimitBytes)
        assertEquals(ProcessMemoryAvailability.Available, snapshot.availability(ProcessMemoryMetric.ResidentBytes))
        assertEquals(ProcessMemoryAvailability.Unsupported, snapshot.availability(ProcessMemoryMetric.PrivateCommittedBytes))
        val denied = procMemorySnapshot(null, 4096)
        assertNull(denied.residentBytes); assertNull(denied.virtualBytes)
        assertEquals(ProcessMemoryAvailability.Unavailable, denied.availability(ProcessMemoryMetric.ResidentBytes))
        assertEquals(ProcessMemoryAvailability.Unavailable, denied.availability(ProcessMemoryMetric.VirtualBytes))
    }

    @Test fun statmRejectsTruncationOversizeUnsignedOverflowAndNonAsciiNumbers() {
        assertEquals(10L to 2L, parseProcStatm("\t10 2 1 4 0 5 0\r\n"))
        for (malformed in listOf("", "1 2", "1 2 3 4 5 6 7 8", "-1 2 3 4 5 6 7", "+1 2 3 4 5 6 7",
            "1 2x 3 4 5 6 7", "١ 2 3 4 5 6 7", "1 2 3 4 5 6 7\u0000", "9223372036854775808 2 3 4 5 6 7",
            "1 2 3 4 5 6 7" + " ".repeat(maximumStatmBytes))) {
            assertNull(parseProcStatm(malformed))
            val snapshot = procMemorySnapshot(malformed, 4096)
            assertNull(snapshot.residentBytes); assertNull(snapshot.virtualBytes)
            assertEquals(ProcessMemoryAvailability.Unavailable, snapshot.availability(ProcessMemoryMetric.ResidentBytes))
        }
    }

    @Test fun pageAndUnsignedByteConversionNeverWrapsOrInventsZeroOnFailure() {
        assertEquals(Long.MAX_VALUE, pagesToMemoryBytes(Long.MAX_VALUE, 1))
        assertEquals(0L, pagesToMemoryBytes(0, 4096))
        assertNull(pagesToMemoryBytes(Long.MAX_VALUE, 4096)); assertNull(pagesToMemoryBytes(-1, 4096))
        assertNull(pagesToMemoryBytes(1, 0)); assertNull(pagesToMemoryBytes(1, -1))
        assertEquals(Long.MAX_VALUE, unsignedMemoryBytes(Long.MAX_VALUE.toULong()))
        assertNull(unsignedMemoryBytes(Long.MAX_VALUE.toULong() + 1uL)); assertNull(unsignedMemoryBytes(ULong.MAX_VALUE))
        val partial = procMemorySnapshot("9223372036854775807 2 0 0 0 0 0", 4096)
        assertEquals(8192L, partial.residentBytes); assertNull(partial.virtualBytes)
        assertEquals(ProcessMemoryAvailability.Unavailable, partial.availability(ProcessMemoryMetric.VirtualBytes))
        assertNull(procMemorySnapshot("1 1 0 0 0 0 0", -1).residentBytes)
    }

    @Test fun browserByteValuesRequireFiniteExactlyRepresentableNonnegativeIntegers() {
        assertEquals(0L, javascriptMemoryBytes(0.0))
        assertEquals(4096L, javascriptMemoryBytes(4096.0))
        assertEquals(9_007_199_254_740_991L, javascriptMemoryBytes(9_007_199_254_740_991.0))
        for (invalid in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -1.0, .5, 9_007_199_254_740_992.0, Long.MAX_VALUE.toDouble()))
            assertNull(javascriptMemoryBytes(invalid))
        val supportedButInvalid = ProcessMemorySnapshot(ProcessMemorySource.BrowserPerformanceMemory,
            ProcessMemoryCapabilities(javascriptHeapUsedBytes = true), javascriptHeapUsedBytes = javascriptMemoryBytes(Double.NaN))
        assertEquals(ProcessMemoryAvailability.Unavailable, supportedButInvalid.availability(ProcessMemoryMetric.JavascriptHeapUsedBytes))
        assertEquals(ProcessMemoryAvailability.Unsupported, supportedButInvalid.availability(ProcessMemoryMetric.ResidentBytes))
        assertFailsWith<IllegalArgumentException> { ProcessMemorySnapshot(ProcessMemorySource.BrowserPerformanceMemory, ProcessMemoryCapabilities(), residentBytes = 1) }
        assertFailsWith<IllegalArgumentException> { ProcessMemorySnapshot(ProcessMemorySource.ProcSelfStatm, procMemoryCapabilities, residentBytes = -1) }
    }
}
