@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.devtools

import kotlin.js.*

internal actual fun sampleProcessMemory(): ProcessMemorySnapshot {
    val sample = browserMemory()
    val capabilities = ProcessMemoryCapabilities(javascriptHeapUsedBytes = sample.hasUsed, javascriptHeapLimitBytes = sample.hasLimit)
    return ProcessMemorySnapshot(ProcessMemorySource.BrowserPerformanceMemory, capabilities,
        javascriptHeapUsedBytes = if (sample.hasUsed) javascriptMemoryBytes(sample.used) else null,
        javascriptHeapLimitBytes = if (sample.hasLimit) javascriptMemoryBytes(sample.limit) else null)
}
private external interface BrowserMemory : JsAny {
    val hasUsed: Boolean; val hasLimit: Boolean
    val used: Double; val limit: Double
}
private fun browserMemory(): BrowserMemory = js("""{
    const result={hasUsed:false,hasLimit:false,used:-1,limit:-1};
    try {
        const performance=globalThis.performance;let memory;
        try{memory=performance?.memory;}
        catch(_){
            // An exposed legacy query that throws is unavailable, rather than a zero-byte sample.
            if(performance&&'memory' in performance){result.hasUsed=true;result.hasLimit=true;}
            return result;
        }
        if(memory&&typeof memory==='object'){
            try{result.hasUsed='usedJSHeapSize' in memory;const value=memory.usedJSHeapSize;if(typeof value==='number')result.used=value;}catch(_){}
            try{result.hasLimit='jsHeapSizeLimit' in memory;const value=memory.jsHeapSizeLimit;if(typeof value==='number')result.limit=value;}catch(_){}
        }
    }catch(_){}
    return result;
}""")
