@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.zip

import com.mcal.io.Source
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import kotlin.coroutines.ContinuationInterceptor

internal class NativeZipWriter(
    private val runtime: NativeZipRuntime,
    private var handle: ULong,
    private val reference: StableRef<ZipSinkBridge>,
    private val closeSink: Boolean,
) : ZipArchiveWriter, NativeZipOwned {
    private val bridge = reference.get()
    private var disposed = false
    private suspend fun prepare() {
        check(handle != 0uL) { "ZIP writer is terminal" }
        bridge.failure = null; bridge.context = currentCoroutineContext().minusKey(ContinuationInterceptor)
    }
    private fun start(name: String, kind: UInt) {
        require(name.length <= 65535) { "ZIP name is too long" }
        val bytes = name.encodeToByteArray(throwOnInvalidSequence = true)
        bytes.usePinned { runtime.api.check(runtime.api.start(handle, if (bytes.isEmpty()) null else it.addressOf(0), bytes.size.toULong(), kind), bridge.failure) }
    }
    override suspend fun addDirectory(name: String) { runtime.access(this) { prepare(); start(name, 2u) } }
    override suspend fun addFile(name: String, source: Source, compression: ZipCompression) {
        runtime.access(this) {
            prepare(); start(name, if (compression == ZipCompression.Stored) 0u else 1u)
            try {
                val bytes = ByteArray(65536)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = source.read(bytes)
                    if (count == -1) break
                    check(count in 1..bytes.size) { "Invalid ZIP input read count" }
                    bytes.usePinned { runtime.api.check(runtime.api.write(handle, it.addressOf(0), count.toULong()), bridge.failure) }
                }
            } catch (error: Throwable) {
                val id = handle; handle = 0uL
                try { runtime.api.check(runtime.api.closeWriter(id)) }
                catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
                throw error
            }
        }
    }
    override suspend fun finish() {
        runtime.access(this) {
            prepare(); val id = handle; handle = 0uL
            runtime.api.check(runtime.api.finish(id), bridge.failure)
        }
    }
    override suspend fun close() { runtime.release(this) }
    override suspend fun dispose() {
        if (disposed) return
        disposed = true
        val id = handle; handle = 0uL
        var failure: Throwable? = null
        try { if (id != 0uL) runtime.api.check(runtime.api.closeWriter(id)) } catch (error: Throwable) { failure = error }
        reference.dispose()
        try { if (closeSink) bridge.sink.close() } catch (error: Throwable) { failure = zipCleanupFailure(failure, error) }
        failure?.let { throw it }
    }
}
