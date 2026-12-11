@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.devtools

import kotlinx.cinterop.*
import platform.darwin.*

internal actual fun sampleProcessMemory(): ProcessMemorySnapshot = memScoped {
    val capabilities = ProcessMemoryCapabilities(residentBytes = true, virtualBytes = true)
    val info = alloc<mach_task_basic_info>()
    val count = alloc<mach_msg_type_number_tVar>()
    val expectedCount = (sizeOf<mach_task_basic_info>() / sizeOf<integer_tVar>()).toUInt()
    count.value = expectedCount
    val result = task_info(mach_task_self_, MACH_TASK_BASIC_INFO.convert(), info.ptr.reinterpret(), count.ptr)
    if (result != KERN_SUCCESS || count.value < expectedCount)
        return@memScoped ProcessMemorySnapshot(ProcessMemorySource.AppleMachTaskBasicInfo, capabilities)
    // mach_task_self_ is the borrowed self task port; no deallocation/foreign-process query.
    ProcessMemorySnapshot(ProcessMemorySource.AppleMachTaskBasicInfo, capabilities,
        residentBytes = unsignedMemoryBytes(info.resident_size.toULong()),
        virtualBytes = unsignedMemoryBytes(info.virtual_size.toULong()))
}
