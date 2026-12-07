@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)
package com.mcal.audio
import kotlinx.cinterop.*
import platform.posix.*
import kotlin.native.OsFamily
import kotlin.native.Platform

private class PosixAudioLibrary(private val handle: COpaquePointer) : AudioLibrary {
    override fun symbol(name: String): COpaquePointer {
        dlsym(handle, name)?.let { return it }
        val lookup = dlsym(handle, "nk_runtime_lookup")?.reinterpret<CFunction<(CPointer<ByteVar>, ULong) -> COpaquePointer?>>()
        if (lookup != null) {
            val bytes = name.encodeToByteArray()
            bytes.usePinned { lookup(it.addressOf(0), bytes.size.toULong()) }?.let { return it }
        }
        throw AudioException(AudioFailure.Internal, "Audio runtime symbol is missing: $name")
    }
    override fun close() { check(dlclose(handle) == 0) { "Cannot unload audio runtime" } }
}
internal actual fun openAudioLibrary(): AudioLibrary {
    val apple = Platform.osFamily == OsFamily.IOS || Platform.osFamily == OsFamily.MACOSX
    val names = if (apple) listOf(null, "libnativekit_runtime.dylib", "libnativekit_audio.dylib")
        else listOf("libnativekit_runtime.so", "libnativekit_audio.so")
    for (name in names) {
        val handle = dlopen(name, RTLD_NOW or RTLD_LOCAL) ?: continue
        val library = PosixAudioLibrary(handle)
        try { if (library.symbol("nk_audio_abi_version").reinterpret<CFunction<() -> UInt>>()() == 1u) return library }
        catch (_: Exception) { }
        library.close()
    }
    throw AudioException(AudioFailure.Internal, "NativeKit audio runtime is not installed")
}
