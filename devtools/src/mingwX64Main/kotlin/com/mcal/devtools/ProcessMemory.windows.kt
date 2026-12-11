@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.devtools

import com.mcal.devtools.interop.windows.nk_devtools_windows_process_memory
import kotlinx.cinterop.*

internal actual fun sampleProcessMemory(): ProcessMemorySnapshot = memScoped {
    val capabilities = ProcessMemoryCapabilities(residentBytes = true, privateCommittedBytes = true)
    val resident = alloc<ULongVar>(); val committed = alloc<ULongVar>()
    if (nk_devtools_windows_process_memory(resident.ptr, committed.ptr) == 0)
        return@memScoped ProcessMemorySnapshot(ProcessMemorySource.WindowsProcessMemoryInfo, capabilities)
    ProcessMemorySnapshot(ProcessMemorySource.WindowsProcessMemoryInfo, capabilities,
        residentBytes = unsignedMemoryBytes(resident.value), privateCommittedBytes = unsignedMemoryBytes(committed.value))
}
