package com.mcal.io

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal actual suspend fun applicationFileSystem(applicationId: String): FileSystem = withContext(Dispatchers.IO) {
    val root = applicationDataRoot().trimEnd('/', '\\') + "/" + applicationId
    createNativeDirectories(root)
    NativeFileSystem(root)
}

internal class NativeFileSystem(private val root: String) : FileSystem() {
    internal fun path(value: String, allowRoot: Boolean = true): String =
        storageSegments(value, allowRoot).let { if (it.isEmpty()) root else "$root/${it.joinToString("/")}" }
    override suspend fun atomicWrite(path: String, bytes: ByteArray) {
        require(bytes.size <= 64 * 1024 * 1024) { "Atomic write exceeds 64 MiB" }
        nativeAtomicWrite(path(path, false), bytes.copyOf())
    }
    override suspend fun exclusiveLease(path: String): IoResource = nativeExclusiveLease(path(path, false))
    override suspend fun openRead(path: String): RandomAccessSource = NativeFiles.openRead(path(path, false))
    override suspend fun openWrite(path: String, mode: FileWriteMode): RandomAccessSink = NativeFiles.openWrite(path(path, false), mode)
    override suspend fun info(path: String): FileInfo? {
        val resolved = path(path)
        return withContext(Dispatchers.IO) { nativePathInfo(resolved) }
    }
    override suspend fun createDirectories(path: String) {
        val segments = storageSegments(path)
        withContext(Dispatchers.IO) {
            var resolved = root
            for (segment in segments) {
                currentCoroutineContext().ensureActive()
                resolved += "/$segment"
                nativeCreateDirectory(resolved)
            }
        }
    }
    override suspend fun delete(path: String): Boolean {
        val resolved = path(path, false)
        return withContext(Dispatchers.IO) { nativeDeletePath(resolved) }
    }
    override suspend fun openDirectory(path: String): DirectoryReader {
        val resolved = path(path)
        var acquired: NativeDirectoryCursor? = null
        try {
            return withContext(Dispatchers.IO) {
                val cursor = nativeDirectory(resolved).also { acquired = it }
                NativeDirectoryReader(cursor)
            }
        } catch (error: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) {
                try { acquired?.close() } catch (closeError: Throwable) { if (error !== closeError) error.addSuppressed(closeError) }
            }
            throw error
        }
    }
}

/** Native OS drivers resolve portable storage paths; applications use FileSystem operations. */
@RequiresOptIn("Only SDK native drivers resolve system file locations.")
public annotation class NativeStorageHostApi

@NativeStorageHostApi
public fun FileSystem.nativeFilePath(path: String): String {
    val (files,resolved)=resolveStorageView(this,path)
    return (files as? NativeFileSystem)?.path(resolved, allowRoot = false)
        ?: throw StorageUnavailableException("This storage has no native file location")
}

private class NativeDirectoryReader(cursor: NativeDirectoryCursor) : DirectoryReader {
    private val lock = Mutex()
    private var cursor: NativeDirectoryCursor? = cursor
    override suspend fun next(): DirectoryEntry? = withContext(Dispatchers.IO) {
        lock.withLock { checkNotNull(cursor) { "Directory is closed" }.next() }
    }
    override suspend fun close() {
        withContext(NonCancellable + Dispatchers.IO) {
            lock.withLock { val old = cursor; cursor = null; old?.close() }
        }
    }
}

private suspend fun createNativeDirectories(path: String) {
    // Platform roots are absolute. Keep the drive prefix for Windows, including UNC roots.
    var offset = path.indexOf('/', startIndex = if (path.startsWith("//")) path.indexOf('/', 2).let { if (it < 0) 2 else it + 1 } else 1)
    while (offset >= 0) {
        currentCoroutineContext().ensureActive()
        nativeCreateDirectory(path.substring(0, offset))
        offset = path.indexOf('/', offset + 1)
    }
    nativeCreateDirectory(path)
}

internal interface NativeDirectoryCursor { fun next(): DirectoryEntry?; fun close() }
internal expect fun applicationDataRoot(): String
internal expect fun nativeCreateDirectory(path: String)
internal expect fun nativePathInfo(path: String): FileInfo?
internal expect fun nativeDeletePath(path: String): Boolean
internal expect fun nativeDirectory(path: String): NativeDirectoryCursor

internal expect suspend fun nativeAtomicWrite(path: String, bytes: ByteArray)
internal expect suspend fun nativeExclusiveLease(path: String): IoResource
