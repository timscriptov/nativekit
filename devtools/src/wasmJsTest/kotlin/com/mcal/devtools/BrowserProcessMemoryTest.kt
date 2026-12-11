@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.devtools

import kotlin.js.*
import kotlin.test.*

private external interface HeapExposure : JsAny {
    val used: Boolean; val limit: Boolean
    val usedReadable: Boolean; val limitReadable: Boolean
}
// Independent feature exposure observation: values can change between the SDK and this read.
private fun heapExposure(): HeapExposure = js("""{
    const result={used:false,limit:false,usedReadable:false,limitReadable:false};
    try{
        const memory=globalThis.performance?.memory;
        if(!memory||typeof memory!=='object')return result;
        result.used='usedJSHeapSize' in memory;result.limit='jsHeapSizeLimit' in memory;
        try{result.usedReadable=Number.isSafeInteger(memory.usedJSHeapSize)&&memory.usedJSHeapSize>=0;}catch(_){}
        try{result.limitReadable=Number.isSafeInteger(memory.jsHeapSizeLimit)&&memory.jsHeapSizeLimit>=0;}catch(_){}
    }catch(_){const exposed=!!globalThis.performance&&'memory' in globalThis.performance;result.used=exposed;result.limit=exposed;}
    return result;
}""")
class BrowserProcessMemoryTest {
    @Test fun builtinReportsOnlyActuallyExposedHeapMetricsAndNeverInfersOsMemory() {
        val exposure = heapExposure()
        val snapshot = ProcessMemory.sample()
        assertEquals(ProcessMemorySource.BrowserPerformanceMemory, snapshot.source)
        for (metric in listOf(ProcessMemoryMetric.ResidentBytes, ProcessMemoryMetric.PrivateCommittedBytes, ProcessMemoryMetric.VirtualBytes)) {
            assertNull(snapshot.value(metric)); assertEquals(ProcessMemoryAvailability.Unsupported, snapshot.availability(metric))
        }
        assertEquals(exposure.used, snapshot.capabilities.javascriptHeapUsedBytes)
        assertEquals(exposure.limit, snapshot.capabilities.javascriptHeapLimitBytes)
        if (exposure.usedReadable) assertTrue(assertNotNull(snapshot.javascriptHeapUsedBytes) >= 0)
        else if (!exposure.used) assertEquals(ProcessMemoryAvailability.Unsupported, snapshot.availability(ProcessMemoryMetric.JavascriptHeapUsedBytes))
        else assertEquals(ProcessMemoryAvailability.Unavailable, snapshot.availability(ProcessMemoryMetric.JavascriptHeapUsedBytes))
        if (exposure.limitReadable) assertTrue(assertNotNull(snapshot.javascriptHeapLimitBytes) >= 0)
        else if (!exposure.limit) assertEquals(ProcessMemoryAvailability.Unsupported, snapshot.availability(ProcessMemoryMetric.JavascriptHeapLimitBytes))
        else assertEquals(ProcessMemoryAvailability.Unavailable, snapshot.availability(ProcessMemoryMetric.JavascriptHeapLimitBytes))
    }
}
