#ifndef NATIVEKIT_DEVTOOLS_PROCESS_MEMORY_WINDOWS_H
#define NATIVEKIT_DEVTOOLS_PROCESS_MEMORY_WINDOWS_H
#ifndef PSAPI_VERSION
#define PSAPI_VERSION 1
#endif
#include <windows.h>
#include <psapi.h>
#include <stdint.h>

/* Header-only module helper, not a NativeKit runtime ABI or an exported process-handle API. */
static inline int nk_devtools_windows_process_memory(uint64_t *resident, uint64_t *committed) {
    if (!resident || !committed) return 0;
    PROCESS_MEMORY_COUNTERS_EX counters = {0};
    counters.cb = sizeof(counters);
    /* GetCurrentProcess returns a borrowed pseudo handle: it must not be closed. */
    if (!GetProcessMemoryInfo(GetCurrentProcess(), (PROCESS_MEMORY_COUNTERS *)&counters, sizeof(counters))) return 0;
    *resident = (uint64_t)counters.WorkingSetSize;
    *committed = (uint64_t)counters.PrivateUsage;
    return 1;
}
#endif
