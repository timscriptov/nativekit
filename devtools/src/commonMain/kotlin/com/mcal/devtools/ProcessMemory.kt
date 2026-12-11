package com.mcal.devtools

/** Provenance identifies the current-process OS API, or the browser's exposed heap accounting. */
public enum class ProcessMemorySource { ProcSelfStatm, WindowsProcessMemoryInfo, AppleMachTaskBasicInfo, BrowserPerformanceMemory }
public enum class ProcessMemoryMetric { ResidentBytes, PrivateCommittedBytes, VirtualBytes, JavascriptHeapUsedBytes, JavascriptHeapLimitBytes }
public enum class ProcessMemoryAvailability { Available, Unsupported, Unavailable }

/** Supported means the backend can query this metric; an individual query may still be unavailable. */
public data class ProcessMemoryCapabilities(
    public val residentBytes: Boolean = false,
    public val privateCommittedBytes: Boolean = false,
    public val virtualBytes: Boolean = false,
    public val javascriptHeapUsedBytes: Boolean = false,
    public val javascriptHeapLimitBytes: Boolean = false,
) {
    public fun supports(metric: ProcessMemoryMetric): Boolean = when (metric) {
        ProcessMemoryMetric.ResidentBytes -> residentBytes
        ProcessMemoryMetric.PrivateCommittedBytes -> privateCommittedBytes
        ProcessMemoryMetric.VirtualBytes -> virtualBytes
        ProcessMemoryMetric.JavascriptHeapUsedBytes -> javascriptHeapUsedBytes
        ProcessMemoryMetric.JavascriptHeapLimitBytes -> javascriptHeapLimitBytes
    }
}

/**
 * Current observations, not peak counters. Independent fields need not describe one atomic instant.
 * Native fields belong only to this process. Browser heap accounting is engine-defined and can be
 * shared/incomplete; it never establishes process RSS, commitment, physical VRAM or app exclusivity.
 */
public data class ProcessMemorySnapshot(
    public val source: ProcessMemorySource,
    public val capabilities: ProcessMemoryCapabilities,
    public val residentBytes: Long? = null,
    /** Windows PROCESS_MEMORY_COUNTERS_EX.PrivateUsage only; never Apple phys_footprint. */
    public val privateCommittedBytes: Long? = null,
    public val virtualBytes: Long? = null,
    public val javascriptHeapUsedBytes: Long? = null,
    public val javascriptHeapLimitBytes: Long? = null,
) {
    init {
        for (metric in ProcessMemoryMetric.entries) value(metric)?.let {
            require(it >= 0 && capabilities.supports(metric)) { "Invalid process-memory observation" }
        }
    }
    public fun value(metric: ProcessMemoryMetric): Long? = when (metric) {
        ProcessMemoryMetric.ResidentBytes -> residentBytes
        ProcessMemoryMetric.PrivateCommittedBytes -> privateCommittedBytes
        ProcessMemoryMetric.VirtualBytes -> virtualBytes
        ProcessMemoryMetric.JavascriptHeapUsedBytes -> javascriptHeapUsedBytes
        ProcessMemoryMetric.JavascriptHeapLimitBytes -> javascriptHeapLimitBytes
    }
    public fun availability(metric: ProcessMemoryMetric): ProcessMemoryAvailability = when {
        value(metric) != null -> ProcessMemoryAvailability.Available
        capabilities.supports(metric) -> ProcessMemoryAvailability.Unavailable
        else -> ProcessMemoryAvailability.Unsupported
    }
}

/** Built-in, thread-safe sampling with no scene, dispatcher, permissions prompt, telemetry or PID input. */
public object ProcessMemory {
    public fun sample(): ProcessMemorySnapshot = sampleProcessMemory()
}
internal expect fun sampleProcessMemory(): ProcessMemorySnapshot

internal fun unsignedMemoryBytes(value: ULong): Long? = if (value <= Long.MAX_VALUE.toULong()) value.toLong() else null
internal fun pagesToMemoryBytes(pages: Long, pageSize: Long): Long? =
    if (pages < 0 || pageSize <= 0 || pages > Long.MAX_VALUE / pageSize) null else pages * pageSize
internal fun javascriptMemoryBytes(value: Double): Long? =
    if (!value.isFinite() || value < 0.0 || value > 9_007_199_254_740_991.0 || value % 1.0 != 0.0) null else value.toLong()

internal val procMemoryCapabilities = ProcessMemoryCapabilities(residentBytes = true, virtualBytes = true)
internal const val maximumStatmBytes: Int = 512

/** Linux statm has seven unsigned decimal page counts. Parse only bounded ASCII, never process names. */
internal fun parseProcStatm(text: String): Pair<Long, Long>? {
    if (text.isEmpty() || text.length > maximumStatmBytes) return null
    var index = 0
    fun whitespace(value: Char) = value == ' ' || value == '\t' || value == '\r' || value == '\n'
    val fields = LongArray(7)
    for (field in fields.indices) {
        while (index < text.length && whitespace(text[index])) index++
        val begin = index
        var value = 0L
        while (index < text.length && text[index] in '0'..'9') {
            val digit = text[index] - '0'
            if (value > (Long.MAX_VALUE - digit) / 10) return null
            value = value * 10 + digit; index++
        }
        if (index == begin || index < text.length && !whitespace(text[index])) return null
        fields[field] = value
    }
    while (index < text.length && whitespace(text[index])) index++
    if (index != text.length) return null
    return fields[0] to fields[1]
}

internal fun procMemorySnapshot(text: String?, pageSize: Long): ProcessMemorySnapshot {
    val pages = text?.let(::parseProcStatm)
    return ProcessMemorySnapshot(ProcessMemorySource.ProcSelfStatm, procMemoryCapabilities,
        residentBytes = pages?.let { pagesToMemoryBytes(it.second, pageSize) },
        virtualBytes = pages?.let { pagesToMemoryBytes(it.first, pageSize) })
}
