@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, com.mcal.io.BrowserStorageHostApi::class)
package com.mcal.io

import kotlin.js.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal external interface OpfsHandle : JsAny { val name: String; val kind: String }
internal external interface OpfsDirectory : JsAny {
    fun getDirectoryHandle(name: String, options: JsAny): Promise<OpfsDirectory>
    fun getFileHandle(name: String, options: JsAny): Promise<BrowserFileHandle>
    fun values(): OpfsIterator
}
internal external interface OpfsIterator : JsAny { fun next(): Promise<OpfsStep> }
internal external interface OpfsStep : JsAny { val done: Boolean; val value: OpfsHandle? }
private external interface OpfsInfo : JsAny { val kind: String; val size: Double }
private external interface OpfsDeletion : JsAny { val removed: Boolean }
private fun available(): Boolean = js("typeof navigator !== 'undefined' && !!navigator.storage && typeof navigator.storage.getDirectory === 'function'")
private fun rootDirectory(): Promise<OpfsDirectory> = js("navigator.storage.getDirectory()")
private fun options(create: Boolean): JsAny = js("({create})")
private fun child(directory: OpfsDirectory, name: String): Promise<OpfsDirectory?> = js("""directory.getDirectoryHandle(name).catch(error => {
    if (error.name === 'NotFoundError') return null;
    throw error;
})""")
private fun lookup(directory: OpfsDirectory, name: String): Promise<OpfsInfo?> = js("""(async () => {
    try {
        const handle = await directory.getFileHandle(name);
        const file = await handle.getFile();
        return {kind: 'file', size: file.size};
    } catch (error) {
        if (error.name === 'NotFoundError') return null;
        if (error.name !== 'TypeMismatchError') throw error;
        try { await directory.getDirectoryHandle(name); return {kind: 'directory', size: 0}; }
        catch (second) { if (second.name === 'NotFoundError') return null; throw second; }
    }
})()""")
private fun remove(directory: OpfsDirectory, name: String): Promise<OpfsDeletion> = js("""(async () => {
    try { await directory.removeEntry(name); return {removed: true}; }
    catch (error) { if (error.name === 'NotFoundError') return {removed: false}; throw error; }
})()""")
private fun closeIterator(iterator: OpfsIterator): Promise<JsAny?> = js("typeof iterator.return === 'function' ? iterator.return() : Promise.resolve(null)")

internal actual suspend fun applicationFileSystem(applicationId: String): FileSystem {
    if (!available()) throw StorageUnavailableException("Origin-private file storage is unavailable in this browser context")
    return storageOperation("Open application storage") {
        val base = rootDirectory().await().getDirectoryHandle("nativekit", options(true)).await()
        BrowserFileSystem(base.getDirectoryHandle(applicationId, options(true)).await(), "nativekit:files/v1/$applicationId/")
    }
}

internal class BrowserFileSystem(private val root: OpfsDirectory, private val lockPrefix: String) : FileSystem() {
    internal suspend fun fileLease(path: String): BrowserFileLease = acquireBrowserFileLease(lockPrefix + path)
    private suspend fun directory(segments: List<String>, create: Boolean = false): OpfsDirectory? {
        var result = root
        for (segment in segments) {
            currentCoroutineContext().ensureActive()
            result = if (create) result.getDirectoryHandle(segment, options(true)).await()
                else child(result, segment).await() ?: return null
        }
        return result
    }
    override suspend fun exclusiveLease(path: String): IoResource = storageOperation("Acquire namespace lease") {
        storageSegments(path, false)
        val lease = acquireBrowserFileLease(lockPrefix + "namespace/" + path)
        object : IoResource {
            private var closed = false
            override suspend fun close() { withContext(NonCancellable) {
                if (!closed) { closed = true; lease.release().await() }
            } }
        }
    }
    override suspend fun atomicWrite(path: String, bytes: ByteArray): Unit = storageOperation("Publish atomic file") {
        require(bytes.size <= 64 * 1024 * 1024)
        val owned = bytes.copyOf()
        val segments = storageSegments(path, false)
        val lease = fileLease(path)
        var writer: BrowserSink? = null
        try {
            val parent = directory(segments.dropLast(1)) ?: throw IoException("Parent directory does not exist")
            val handle = parent.getFileHandle(segments.last(), options(true)).await()
            val active = BrowserFiles.openWrite(handle) as BrowserSink
            writer = active
            active.writeAt(0, owned)
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) { active.close() }
        } catch (error: Throwable) {
            withContext(NonCancellable) { try { writer?.abort() } catch (closing: Throwable) { if (closing !== error) error.addSuppressed(closing) } }
            throw error
        } finally { withContext(NonCancellable) { lease.release().await() } }
    }
    override suspend fun openRead(path: String): RandomAccessSource {
        val segments = storageSegments(path, false)
        return storageOperation("Open file") {
            val parent = directory(segments.dropLast(1)) ?: throw IoException("Parent directory does not exist")
            BrowserFiles.openRead(parent.getFileHandle(segments.last(), options(false)).await())
        }
    }
    override suspend fun openWrite(path: String, mode: FileWriteMode): RandomAccessSink {
        val segments = storageSegments(path, false)
        return storageOperation("Open file") {
            val lease = fileLease(path)
            try {
                val parent = directory(segments.dropLast(1)) ?: throw IoException("Parent directory does not exist")
                val handle = parent.getFileHandle(segments.last(), options(mode != FileWriteMode.OpenExisting)).await()
                LeasedBrowserSink(BrowserFiles.openWrite(handle, mode), lease)
            } catch (error: Throwable) {
                withContext(NonCancellable) {
                    try { lease.release().await() }
                    catch (closing: Throwable) { if (closing !== error) error.addSuppressed(closing) }
                }
                throw error
            }
        }
    }
    override suspend fun info(path: String): FileInfo? {
        val segments = storageSegments(path)
        if (segments.isEmpty()) return FileInfo(FileKind.Directory)
        return storageOperation("Stat path") {
            val parent = directory(segments.dropLast(1)) ?: return@storageOperation null
            val value = lookup(parent, segments.last()).await() ?: return@storageOperation null
            if (value.kind == "directory") FileInfo(FileKind.Directory)
            else {
                val size = value.size
                if (!size.isFinite() || size < 0 || size > 9007199254740991.0 || size != size.toLong().toDouble())
                    throw IoLimitException("File size exceeds exact browser offsets")
                FileInfo(FileKind.File, size.toLong())
            }
        }
    }
    override suspend fun createDirectories(path: String) {
        val segments = storageSegments(path)
        storageOperation("Create directories") { directory(segments, true) }
    }
    override suspend fun delete(path: String): Boolean {
        val segments = storageSegments(path, false)
        return storageOperation("Delete path") {
            val lease = fileLease(path)
            try {
                val parent = directory(segments.dropLast(1)) ?: return@storageOperation false
                remove(parent, segments.last()).await().removed
            } finally { withContext(NonCancellable) { lease.release().await() } }
        }
    }
    override suspend fun openDirectory(path: String): DirectoryReader {
        val segments = storageSegments(path)
        return storageOperation("Open directory") {
            val directory = directory(segments) ?: throw IoException("Directory does not exist")
            BrowserDirectoryReader(directory.values())
        }
    }
    internal suspend fun newFile(path: String): BrowserNewFile {
        val segments = storageSegments(path, false)
        val lease = fileLease(path)
        var owned: BrowserNewFile? = null
        try {
            // Metadata creation cannot be aborted; retain its result so cancellation can remove it.
            withContext(NonCancellable) {
                val parent = directory(segments.dropLast(1)) ?: throw IoException("Parent directory does not exist")
                if (lookup(parent, segments.last()).await() != null) throw IoException("Recording destination already exists")
                val handle = parent.getFileHandle(segments.last(), options(true)).await()
                val created = BrowserNewFile(parent, segments.last(), handle, lease)
                owned = created
                created.open()
            }
            currentCoroutineContext().ensureActive()
            return checkNotNull(owned)
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                try { owned?.closeAndJoin() ?: lease.release().await() }
                catch (closing: Throwable) { if (closing !== error) error.addSuppressed(closing) }
            }
            throw error
        }
    }
}

private class BrowserDirectoryReader(iterator: OpfsIterator) : DirectoryReader {
    private val lock = Mutex()
    private var iterator: OpfsIterator? = iterator
    private var ended = false
    override suspend fun next(): DirectoryEntry? = lock.withLock {
        val active = checkNotNull(iterator) { "Directory is closed" }
        if (ended) return@withLock null
        try {
            storageOperation("Read directory") {
                val step = active.next().await()
                if (step.done) { ended = true; null }
                else {
                    val handle = checkNotNull(step.value)
                    DirectoryEntry(handle.name, if (handle.kind == "directory") FileKind.Directory else FileKind.File)
                }
            }
        } catch (error: Throwable) {
            iterator = null
            withContext(NonCancellable) {
                try { closeIterator(active).await() } catch (closing: Throwable) { if (error !== closing) error.addSuppressed(closing) }
            }
            throw error
        }
    }
    override suspend fun close() {
        withContext(NonCancellable) {
            lock.withLock {
                val active = iterator ?: return@withLock
                iterator = null
                storageOperation("Close directory") { closeIterator(active).await() }
            }
        }
    }
}
