@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.coroutines.DelicateCoroutinesApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
package com.mcal.zip

import com.mcal.io.*
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.ContinuationInterceptor

/**
 * One explicitly owned ZIP worker, shared by its archives and writers. File/network I/O may
 * suspend on its own dispatcher. Callbacks must not re-enter this runtime or its archives.
 * Closing waits for operations, child readers, sources and sinks before unloading Rust.
 */
public class NativeZipRuntime private constructor(
    internal val api: ZipApi,
    private val worker: CoroutineDispatcher,
    private val stopWorker: () -> Unit,
) : IoResource {
    private val gate = Mutex()
    private val resources = mutableListOf<NativeZipOwned>()
    private var closed = false
    private var closeFailure: Throwable? = null

    internal suspend fun <T> access(owner: NativeZipOwned, operation: suspend () -> T): T {
        if (activeZipCall(this) != null) {
            check(!closed && resources.any { it === owner }) { "ZIP resource is closed" }
            return withZipCall(this, owner, operation)
        }
        return gate.withLock {
            check(!closed && resources.any { it === owner }) { "ZIP resource is closed" }
            withContext(worker) { withZipCall(this@NativeZipRuntime, owner, operation) }
        }
    }
    internal suspend fun release(owner: NativeZipOwned) {
        val nested = activeZipCall(this)
        withContext(NonCancellable) {
            if (nested != null) {
                if (resources.none { it === owner }) return@withContext
                withZipCleanup(this@NativeZipRuntime, owner, nested) { if (resources.remove(owner)) owner.dispose() }
                return@withContext
            }
            gate.withLock {
                if (resources.none { it === owner }) return@withLock
                withContext(worker) {
                    withZipCleanup(this@NativeZipRuntime, owner, null) { if (resources.remove(owner)) owner.dispose() }
                }
            }
        }
    }
    internal suspend fun releaseEntry(owner: NativeZipArchive, entry: NativeZipEntrySource) {
        val nested = activeZipCall(this)
        withContext(NonCancellable) {
            if (nested != null) {
                withZipCleanup(this@NativeZipRuntime, entry, nested) { if (resources.any { it === owner }) owner.disposeEntry(entry) }
                return@withContext
            }
            gate.withLock {
                if (!resources.any { it === owner }) return@withLock
                withContext(worker) { withZipCleanup(this@NativeZipRuntime, entry, null) { owner.disposeEntry(entry) } }
            }
        }
    }

    /** With closeSource=true, this call owns source, including cancellation or opening failure. */
    public suspend fun openArchive(source: RandomAccessSource, limits: ZipLimits = ZipLimits(), closeSource: Boolean = true): ZipArchive {
        var cleanupOwner: NativeZipOwned? = null
        var reference: StableRef<ZipSourceBridge>? = null
        var handle = 0uL
        try {
            check(activeZipCall(this) == null) { "ZIP resources must be opened outside an active operation" }
            return gate.withLock {
                check(!closed) { "ZIP runtime is closed" }
                val lease = NativeZipCleanup {
                    var failure: Throwable? = null
                    try { if (handle != 0uL) api.check(api.closeReader(handle)) } catch (error: Throwable) { failure = error }
                    reference?.dispose()
                    try { if (closeSource) source.close() } catch (error: Throwable) { failure = zipCleanupFailure(failure, error) }
                    failure?.let { throw it }
                }
                resources += lease; cleanupOwner = lease
                withContext(worker) { withZipCall(this@NativeZipRuntime, this@NativeZipRuntime) {
                    ensureActive()
                    val size = source.size(); require(size >= 0)
                    val bridge = ZipSourceBridge(source, currentCoroutineContext().minusKey(ContinuationInterceptor))
                    val ref = StableRef.create(bridge); reference = ref
                    memScoped {
                        val descriptor = allocArray<ULongVar>(3)
                        descriptor[0] = size.toULong()
                        val pointers = descriptor.reinterpret<COpaquePointerVar>()
                        pointers[1] = ref.asCPointer(); pointers[2] = staticCFunction(::zipReadAt).reinterpret()
                        val result = alloc<ULongVar>(); result.value = 0uL
                        val status = api.openReader(descriptor, zipLimits(limits), result.ptr)
                        handle = result.value; api.check(status, bridge.failure)
                        check(handle != 0uL)
                    }
                    val entries = readEntries(api, handle, limits)
                    val archive = NativeZipArchive(this@NativeZipRuntime, handle, ref, closeSource, entries)
                    resources += archive; resources.remove(lease); cleanupOwner = archive; reference = null; handle = 0uL
                    archive
                } }
            }
        } catch (error: Throwable) {
            try {
                val owned = cleanupOwner
                if (owned != null) release(owned) else if (closeSource) withContext(NonCancellable) { source.close() }
            } catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
            throw error
        }
    }

    /** close without finish leaves a partial prefix; the host controls deleting/rolling it back. */
    public suspend fun createArchive(destination: Sink, limits: ZipLimits = ZipLimits(), closeSink: Boolean = true): ZipArchiveWriter {
        var cleanupOwner: NativeZipOwned? = null
        var reference: StableRef<ZipSinkBridge>? = null
        var handle = 0uL
        try {
            check(activeZipCall(this) == null) { "ZIP resources must be opened outside an active operation" }
            return gate.withLock {
                check(!closed) { "ZIP runtime is closed" }
                val lease = NativeZipCleanup {
                    var failure: Throwable? = null
                    try { if (handle != 0uL) api.check(api.closeWriter(handle)) } catch (error: Throwable) { failure = error }
                    reference?.dispose()
                    try { if (closeSink) destination.close() } catch (error: Throwable) { failure = zipCleanupFailure(failure, error) }
                    failure?.let { throw it }
                }
                resources += lease; cleanupOwner = lease
                withContext(worker) { withZipCall(this@NativeZipRuntime, this@NativeZipRuntime) {
                    ensureActive()
                    val bridge = ZipSinkBridge(destination, currentCoroutineContext().minusKey(ContinuationInterceptor))
                    val ref = StableRef.create(bridge); reference = ref
                    memScoped {
                        val descriptor = allocArray<COpaquePointerVar>(3)
                        descriptor[0] = ref.asCPointer(); descriptor[1] = staticCFunction(::zipWrite).reinterpret()
                        descriptor[2] = staticCFunction(::zipFlush).reinterpret()
                        val result = alloc<ULongVar>(); result.value = 0uL
                        val status = api.openWriter(descriptor, zipLimits(limits), result.ptr)
                        handle = result.value; api.check(status, bridge.failure); check(handle != 0uL)
                    }
                    val archive = NativeZipWriter(this@NativeZipRuntime, handle, ref, closeSink)
                    resources += archive; resources.remove(lease); cleanupOwner = archive; reference = null; handle = 0uL
                    archive
                } }
            }
        } catch (error: Throwable) {
            try {
                val owned = cleanupOwner
                if (owned != null) release(owned) else if (closeSink) withContext(NonCancellable) { destination.close() }
            } catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
            throw error
        }
    }

    override suspend fun close() {
        check(activeZipCall(this) == null) { "A ZIP runtime cannot close inside its active operation" }
        withContext(NonCancellable) {
            gate.withLock {
                if (closed) { closeFailure?.let { throw it }; return@withLock }
                closed = true
                var failure: Throwable? = null
                try {
                    withContext(worker) { withZipCleanup(this@NativeZipRuntime, this@NativeZipRuntime, null) {
                        val owned = resources.asReversed().toList(); resources.clear()
                        for (resource in owned) {
                            try { resource.dispose() } catch (error: Throwable) { failure = zipCleanupFailure(failure, error) }
                        }
                        try { api.library.close() } catch (error: Throwable) { failure = zipCleanupFailure(failure, error) }
                    } }
                } finally { stopWorker() }
                closeFailure = failure
                failure?.let { throw it }
            }
        }
    }
    public companion object {
        public suspend fun open(libraryPath: String? = null): NativeZipRuntime {
            check(sizeOf<COpaquePointerVar>() == 8L) { "NativeKit currently targets 64-bit native platforms" }
            val worker = newSingleThreadContext("NativeKit ZIP")
            var library: ZipLibrary? = null
            try {
                return withContext(worker) {
                    val loaded = openZipLibrary(libraryPath); library = loaded
                    val api = ZipApi(loaded); check(api.version() == 1u) { "Unsupported ZIP ABI" }
                    NativeZipRuntime(api, worker) { worker.close() }
                }
            } catch (error: Throwable) {
                try { withContext(NonCancellable + worker) { library?.close() } }
                catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
                finally { worker.close() }
                throw error
            }
        }
    }
}
internal interface NativeZipOwned { suspend fun dispose() }

private fun readEntries(api: ZipApi, handle: ULong, limits: ZipLimits): List<ZipEntry> = memScoped {
    val count = alloc<ULongVar>(); api.check(api.count(handle, count.ptr))
    check(count.value <= limits.entries.toULong()) { "Invalid ZIP entry count" }
    val buffer = allocArray<ULongVar>(5)
    List(count.value.toInt()) { index ->
        api.check(api.info(handle, index.toULong(), buffer))
        check(buffer[0] <= Long.MAX_VALUE.toULong() && buffer[1] <= Long.MAX_VALUE.toULong())
        val fields = buffer.reinterpret<UIntVar>()
        val flags = fields[6]; check(fields[9] == 0u && flags and 15u == flags)
        fun name(length: UInt, safe: Boolean): String {
            check(length <= limits.nameBytes.toUInt()) { "Invalid ZIP name length" }
            val bytes = ByteArray(length.toInt())
            bytes.usePinned { api.check(api.name(handle, index.toULong(), if (safe) 1u else 0u,
                if (bytes.isEmpty()) null else it.addressOf(0), bytes.size.toULong())) }
            return bytes.decodeToString(throwOnInvalidSequence = true)
        }
        ZipEntry(index, name(fields[7], false), if (flags and 8u != 0u) name(fields[8], true) else null,
            if (flags and 2u != 0u) ZipEntryKind.Symlink else if (flags and 1u != 0u) ZipEntryKind.Directory else ZipEntryKind.File,
            buffer[0].toLong(), buffer[1].toLong(), fields[4], fields[5].toInt(), flags and 4u != 0u)
    }
}

private class NativeZipCleanup(private val cleanup: suspend () -> Unit) : NativeZipOwned {
    override suspend fun dispose() { cleanup() }
}
