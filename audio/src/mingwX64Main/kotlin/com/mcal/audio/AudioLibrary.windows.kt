@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.audio
import kotlinx.cinterop.*
import platform.windows.*

private class WindowsAudioLibrary(private val handle: HMODULE) : AudioLibrary {
    override fun symbol(name: String): COpaquePointer {
        GetProcAddress(handle, name)?.reinterpret<ByteVar>()?.let { return it }
        val lookup = GetProcAddress(handle, "nk_runtime_lookup")?.reinterpret<CFunction<(CPointer<ByteVar>, ULong) -> COpaquePointer?>>()
        if (lookup != null) {
            val bytes = name.encodeToByteArray()
            bytes.usePinned { lookup(it.addressOf(0), bytes.size.toULong()) }?.let { return it }
        }
        throw AudioException(AudioFailure.Internal, "Audio runtime symbol is missing: $name")
    }
    override fun close() { check(FreeLibrary(handle) != 0) { "Cannot unload audio runtime" } }
}
internal actual fun openAudioLibrary(): AudioLibrary {
    for (name in listOf("nativekit_audio.dll", "nativekit_runtime.dll")) {
        val handle = LoadLibraryW(name) ?: continue
        val library = WindowsAudioLibrary(handle)
        try { if (library.symbol("nk_audio_abi_version").reinterpret<CFunction<() -> UInt>>()() == 1u) return library }
        catch (_: Exception) { }
        library.close()
    }
    throw AudioException(AudioFailure.Internal, "NativeKit audio runtime is not installed")
}
