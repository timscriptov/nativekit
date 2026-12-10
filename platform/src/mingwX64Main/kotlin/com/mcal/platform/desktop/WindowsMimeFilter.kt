@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.platform.desktop

import com.mcal.platform.SystemServiceUnavailableException
import kotlinx.cinterop.*
import platform.windows.*

/** Resolve MIME types through the OS registry; never silently broaden an unknown filter. */
internal fun windowsPickerFilter(types: List<String>): String {
    if (types.isEmpty()) return "All files\u0000*.*\u0000\u0000"
    require(types.size <= 32 && types.all { it.matches(Regex("[A-Za-z0-9!#$&^_.+\\-]+/([A-Za-z0-9!#$&^_.+\\-]+|\\*)")) })
    val library = memScoped { LoadLibraryExW("advapi32.dll".wcstr.ptr, null, LOAD_LIBRARY_SEARCH_SYSTEM32.toUInt()) }
        ?: throw SystemServiceUnavailableException("Windows registry is unavailable")
    try { return memScoped {
        fun sym(name: String): COpaquePointer = GetProcAddress(library, name.cstr.ptr)?.reinterpret<ByteVar>()
            ?: throw SystemServiceUnavailableException("Windows registry is missing $name")
        val open = sym("RegOpenKeyExW").reinterpret<CFunction<(COpaquePointer?, CPointer<UShortVar>, UInt, UInt, CPointer<COpaquePointerVar>) -> Int>>()
        val query = sym("RegQueryValueExW").reinterpret<CFunction<(COpaquePointer, CPointer<UShortVar>, COpaquePointer?, CPointer<UIntVar>, CPointer<ByteVar>, CPointer<UIntVar>) -> Int>>()
        val enumerate = sym("RegEnumKeyExW").reinterpret<CFunction<(COpaquePointer, UInt, CPointer<UShortVar>, CPointer<UIntVar>, COpaquePointer?, COpaquePointer?, COpaquePointer?, COpaquePointer?) -> Int>>()
        val close = sym("RegCloseKey").reinterpret<CFunction<(COpaquePointer) -> Int>>()
        val root = interpretCPointer<ByteVar>(0xffffffff80000000UL.toLong())
        val base = alloc<COpaquePointerVar>()
        if (open(root, "MIME\\Database\\Content Type".wcstr.ptr, 0u, KEY_READ.toUInt(), base.ptr) != 0)
            throw SystemServiceUnavailableException("Windows MIME registry is unavailable")
        val key = checkNotNull(base.value)
        try {
            val candidates = mutableSetOf<String>()
            for (type in types) if (!type.endsWith("/*")) candidates.add(type.lowercase())
            if (types.any { it.endsWith("/*") }) {
                var finished = false
                for (index in 0 until 4096) {
                    val code = memScoped {
                        val name = allocArray<UShortVar>(512); val length = alloc<UIntVar>(); length.value = 512u
                        val result = enumerate(key, index.toUInt(), name, length.ptr, null, null, null, null)
                        if (result == 0) {
                            val value = name.toKStringFromUtf16().lowercase()
                            if (types.any { it.endsWith("/*") && value.startsWith(it.dropLast(1), ignoreCase = true) }) candidates.add(value)
                        }
                        result
                    }
                    if (code == 259) { finished = true; break }
                    if (code != 0 && code != 234) throw SystemServiceUnavailableException("Cannot enumerate Windows MIME types")
                }
                if (!finished) throw SystemServiceUnavailableException("Windows MIME registry exceeds the enumeration limit")
            }
            val resolved = mutableMapOf<String, String>()
            for (candidate in candidates) memScoped {
                val subkey = alloc<COpaquePointerVar>()
                if (open(key, candidate.wcstr.ptr, 0u, KEY_READ.toUInt(), subkey.ptr) == 0) {
                    val entry = checkNotNull(subkey.value)
                    try {
                        val bytes = allocArray<UShortVar>(512); val count = alloc<UIntVar>(); count.value = 1024u
                        val kind = alloc<UIntVar>()
                        if (query(entry, "Extension".wcstr.ptr, null, kind.ptr, bytes.reinterpret(), count.ptr) == 0 &&
                            kind.value == 1u && count.value in 2u..1022u && count.value % 2u == 0u) {
                            bytes[(count.value / 2u).toInt()] = 0u
                            val extension = bytes.toKStringFromUtf16()
                            if (extension.matches(Regex("\\.[A-Za-z0-9_+\\-]{1,32}"))) resolved[candidate] = extension.lowercase()
                        }
                    } finally { close(entry) }
                }
            }
            if (types.any { type ->
                if (type.endsWith("/*")) resolved.keys.none { it.startsWith(type.dropLast(1), ignoreCase = true) }
                else type.lowercase() !in resolved
            }) throw SystemServiceUnavailableException("A requested MIME type has no registered Windows file extension")
            val extensions = resolved.values.toSet()
            "Matching files\u0000" + extensions.joinToString(";") { "*$it" } + "\u0000All files\u0000*.*\u0000\u0000"
        } finally { close(key) }
    } } finally { FreeLibrary(library) }
}
