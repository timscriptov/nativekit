@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.qr

import kotlinx.cinterop.*
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/** The factory and every codec keep their own library reference. */
internal class NativeQrRuntime private constructor(
    private var library: QrLibrary?, private val path: String?,
) : QrRuntime {
    private val lock = SynchronizedObject()

    override fun create(): QrCodec = synchronized(lock) {
        check(library != null) { "QR runtime is closed" }
        NativeQrCodec.open(path)
    }

    override fun close(): Unit = synchronized(lock) {
        val owned = library ?: return@synchronized
        library = null
        owned.close()
    }

    companion object {
        fun open(path: String?): NativeQrRuntime {
            val library = openQrLibrary(path)
            try {
                val version = library.symbol("nk_qr_abi_version").reinterpret<CFunction<() -> UInt>>()
                check(version() == 1u) { "Unsupported QR ABI" }
                return NativeQrRuntime(library, path)
            } catch (error: Throwable) {
                try { library.close() } catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
                throw error
            }
        }
    }
}
