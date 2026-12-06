@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.zip

import com.mcal.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** An owned browser worker. Package the matching ZIP resources beside the application. */
internal class WasmZipRuntime private constructor(private var bridge: ZipBridge?) : ZipRuntime {
    private val gate = Mutex()
    private val resources = mutableListOf<WasmZipOwned>()
    private var closeFailure: Throwable? = null
    private fun calls(owner: WasmZipOwned): ZipBridge {
        check(resources.any { it === owner }) { "ZIP resource is closed" }
        return checkNotNull(bridge) { "ZIP runtime is closed" }
    }
    internal suspend fun <T> access(owner: WasmZipOwned, operation: suspend (ZipBridge) -> T): T {
        if (activeZipCall(this) != null) return withZipCall(this, owner) { operation(calls(owner)) }
        return gate.withLock { withZipCall(this, owner) { operation(calls(owner)) } }
    }
    internal suspend fun release(owner: WasmZipOwned) {
        val nested = activeZipCall(this)
        withContext(NonCancellable) {
            suspend fun dispose() {
                val calls = bridge ?: return
                if (resources.none { it === owner }) return
                withZipCleanup(this@WasmZipRuntime, owner, nested) {
                    resources.remove(owner); owner.dispose(calls)
                }
            }
            if (nested != null) dispose() else gate.withLock { dispose() }
        }
    }
    internal suspend fun releaseEntry(owner: WasmZipArchive, entry: WasmZipEntrySource) {
        val nested = activeZipCall(this)
        withContext(NonCancellable) {
            suspend fun dispose() {
                val calls = bridge ?: return
                if (resources.none { it === owner }) return
                withZipCleanup(this@WasmZipRuntime, entry, nested) { owner.disposeEntry(entry, calls) }
            }
            if (nested != null) dispose() else gate.withLock { dispose() }
        }
    }
    override suspend fun openArchive(source: RandomAccessSource, limits: ZipLimits, closeSource: Boolean): ZipArchive {
        var acquired: WasmZipArchive? = null
        try {
            check(activeZipCall(this) == null) { "ZIP resources must be opened outside an active operation" }
            return gate.withLock {
                val calls = checkNotNull(bridge) { "ZIP runtime is closed" }
                withZipCall(this, this) {
                    val size = source.size(); require(size in 0..9007199254740991L)
                    val input = WasmZipSourceBridge(source, size, currentCoroutineContext())
                    val reply = zipReply(calls.openSource(size.toDouble(), input.provider, limits.browserValues()))
                    try {
                        currentCoroutineContext().ensureActive(); checkZip(reply, input.failure); check(reply.handle > 0)
                        val entries = readEntries(reply, limits)
                        WasmZipArchive(this@WasmZipRuntime, reply.handle, entries, input, closeSource).also { resources += it; acquired = it }
                    } catch (error: Throwable) {
                        if (reply.status == 0 && reply.handle > 0) {
                            try { checkZip(zipReply(calls.closeReader(reply.handle))) }
                            catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
                        }
                        throw error
                    }
                }
            }
        } catch (error: Throwable) {
            try {
                val owned = acquired
                if (owned != null) owned.close() else if (closeSource) withContext(NonCancellable) { source.close() }
            } catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
            throw error
        }
    }
    /** This call owns destination on failure too, unless closeSink=false is explicit. */
    override suspend fun createArchive(destination: Sink, limits: ZipLimits, closeSink: Boolean): ZipArchiveWriter {
        var acquired: WasmZipWriter? = null
        try {
            check(activeZipCall(this) == null) { "ZIP resources must be opened outside an active operation" }
            return gate.withLock {
                val calls = checkNotNull(bridge) { "ZIP runtime is closed" }
                withZipCall(this, this) {
                    val reply = zipReply(calls.openOutput(limits.browserValues()))
                    try {
                        checkZip(reply); check(reply.handle > 0); currentCoroutineContext().ensureActive()
                        WasmZipWriter(this@WasmZipRuntime, reply.handle, destination, closeSink).also { resources += it; acquired = it }
                    } catch (error: Throwable) {
                        if (reply.status == 0 && reply.handle > 0) {
                            try { checkZip(zipReply(calls.closeOutput(reply.handle))) }
                            catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
                        }
                        throw error
                    }
                }
            }
        } catch (error: Throwable) {
            try {
                val owned = acquired
                if (owned != null) owned.close() else if (closeSink) withContext(NonCancellable) { destination.close() }
            } catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
            throw error
        }
    }
    override suspend fun close() {
        check(activeZipCall(this) == null) { "A ZIP runtime cannot close inside its active operation" }
        withContext(NonCancellable) {
            gate.withLock {
                val calls = bridge
                if (calls == null) { closeFailure?.let { throw it }; return@withLock }
                val owned = resources.asReversed().toList(); resources.clear()
                var failure: Throwable? = null
                withZipCleanup(this@WasmZipRuntime, this@WasmZipRuntime, null) {
                    for (resource in owned) {
                        try { resource.dispose(calls) } catch (error: Throwable) { failure = zipCleanupFailure(failure, error) }
                    }
                    try { checkZip(zipReply(calls.close())) } catch (error: Throwable) { failure = zipCleanupFailure(failure, error) }
                }
                bridge = null; closeFailure = failure
                failure?.let { throw it }
            }
        }
    }
    public companion object {
        /** URLs are trusted application assets, never paths read from an archive. */
        public suspend fun load(moduleUrl: String = "nativekit/zip/nativekit-zip.mjs", wasmUrl: String? = null, workerUrl: String? = null): WasmZipRuntime {
            require(moduleUrl.isNotBlank())
            val module = importZipModule(zipModuleUrl(moduleUrl)).await()
            val pending = module.openZipRuntime(wasmUrl, workerUrl)
            return try { WasmZipRuntime(pending.await()) }
            catch (error: CancellationException) { closeLateZip(pending); throw error }
        }
    }
}
internal interface WasmZipOwned { suspend fun dispose(calls: ZipBridge) }
private fun readEntries(reply: ZipReply, limits: ZipLimits): List<ZipEntry> {
    check(reply.entries.length <= limits.entries)
    var total = 0L; var names = 0L
    fun size(value: Double, maximum: Long): Long {
        check(value.isFinite() && value >= 0 && value <= maximum.toDouble() && value == value.toLong().toDouble()) { "Invalid ZIP entry size" }
        return value.toLong()
    }
    fun name(value: String): String {
        val bytes = value.encodeToByteArray(throwOnInvalidSequence = true).size
        check(bytes <= limits.nameBytes)
        names += bytes; check(names <= limits.retainedNameBytes)
        return value
    }
    return List(reply.entries.length) { index ->
        val entry = checkNotNull(reply.entries[index]); check(entry.index == index)
        val length = size(entry.size, limits.entryBytes)
        total += length; check(total <= limits.totalBytes)
        val crc = size(entry.crc32, UInt.MAX_VALUE.toLong()).toUInt()
        val kind = when (entry.kind) { "file" -> ZipEntryKind.File; "directory" -> ZipEntryKind.Directory; "symlink" -> ZipEntryKind.Symlink; else -> error("Invalid ZIP entry kind") }
        check(entry.compression in 0..65535)
        ZipEntry(index, name(entry.name), entry.safeName?.let(::name), kind, length,
            size(entry.compressedSize, limits.archiveBytes), crc, entry.compression, entry.encrypted)
    }
}
