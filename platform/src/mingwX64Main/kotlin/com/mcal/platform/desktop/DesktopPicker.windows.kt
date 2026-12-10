@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
package com.mcal.platform.desktop

import com.mcal.platform.FilePickerOptions
import com.mcal.platform.SystemServiceUnavailableException
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import platform.windows.*
import platform.posix.memset
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong

private class DialogState {
    val cancelled = AtomicInt(0)
    val window = AtomicLong(0)
    fun cancel() {
        cancelled.store(1)
        val handle = window.load()
        if (handle != 0L) PostMessageW(interpretCPointer<ByteVar>(handle)?.reinterpret(), WM_CLOSE.toUInt(), 0u, 0)
    }
}

internal actual suspend fun desktopPickPaths(parent: String, options: FilePickerOptions): List<String> = coroutineScope {
    if (options.mediaTypes.isNotEmpty()) throw SystemServiceUnavailableException("Windows MIME filters are unavailable")
    val state = DialogState()
    val task = async(Dispatchers.IO) { openWindowsDialog(parent, options.multiple, state) }
    try { task.await() }
    finally {
        if (!task.isCompleted) {
            state.cancel()
            withContext(NonCancellable) { task.join() }
        }
    }
}

private fun openWindowsDialog(parent: String, multiple: Boolean, state: DialogState): List<String> = memScoped {
    val library = LoadLibraryExW("comdlg32.dll".wcstr.ptr, null, LOAD_LIBRARY_SEARCH_SYSTEM32.toUInt())
        ?: throw SystemServiceUnavailableException("Windows file dialog is unavailable")
    try {
        val get = checkNotNull(GetProcAddress(library, "GetOpenFileNameW".cstr.ptr))
            .reinterpret<CFunction<(CPointer<OPENFILENAMEW>) -> Int>>()
        val extendedError = checkNotNull(GetProcAddress(library, "CommDlgExtendedError".cstr.ptr))
            .reinterpret<CFunction<() -> UInt>>()
        val buffer = allocArray<UShortVar>(32768)
        memset(buffer, 0, (32768 * sizeOf<UShortVar>()).convert())
        val filter = allocArray<UShortVar>(15)
        val filterText = "All files\u0000*.*\u0000\u0000"
        filterText.forEachIndexed { index, c -> filter[index] = c.code.toUShort() }
        val request = alloc<OPENFILENAMEW>()
        memset(request.ptr, 0, sizeOf<OPENFILENAMEW>().convert())
        val reference = StableRef.create(state)
        try {
            request.lStructSize = sizeOf<OPENFILENAMEW>().toUInt()
            request.hwndOwner = interpretCPointer<ByteVar>(parent.toLong())?.reinterpret()
            request.lpstrFilter = filter; request.lpstrFile = buffer; request.nMaxFile = 32768u
            request.Flags = (OFN_EXPLORER or OFN_FILEMUSTEXIST or OFN_PATHMUSTEXIST or OFN_ENABLEHOOK or
                (if (multiple) OFN_ALLOWMULTISELECT else 0)).toUInt()
            request.lCustData = reference.asCPointer().rawValue.toLong()
            request.lpfnHook = staticCFunction(::windowsPickerHook)
            if (state.cancelled.load() != 0) return@memScoped emptyList<String>()
            if (get(request.ptr) == 0) {
                val code = extendedError()
                if (code == 0u || state.cancelled.load() != 0) return@memScoped emptyList<String>()
                error("Windows file dialog failed ($code)")
            }
            val first = buffer.toKStringFromUtf16()
            var index = first.length + 1
            check(index < 32768) { "Windows dialog returned an invalid file buffer" }
            if (!multiple || buffer[index].toInt() == 0) return@memScoped listOf(first)
            val paths = mutableListOf<String>()
            while (index < 32768 && buffer[index].toInt() != 0) {
                val name = buffer.plus(index).toKStringFromUtf16()
                check(paths.size < 256) { "Windows dialog returned too many files" }
                paths.add(first.trimEnd('\\', '/') + "\\" + name); index += name.length + 1
            }
            paths
        } finally { state.window.store(0); reference.dispose() }
    } finally { FreeLibrary(library) }
}

private fun windowsPickerHook(window: HWND?, message: UInt, wparam: ULong, lparam: Long): ULong {
    if (message == WM_INITDIALOG.toUInt()) {
        val request = interpretCPointer<OPENFILENAMEW>(lparam)?.pointed ?: return 0u
        val state = interpretCPointer<ByteVar>(request.lCustData)?.asStableRef<DialogState>()?.get() ?: return 0u
        val dialog = GetParent(window) ?: window
        state.window.store(dialog?.rawValue?.toLong() ?: 0L)
        if (state.cancelled.load() != 0) state.cancel()
    }
    return 0u
}
