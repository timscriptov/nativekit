package com.mcal.io

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal fun resolveStorageView(files: FileSystem,path: String): Pair<FileSystem,String> {
    var current=files to path
    repeat(32) { val next=current.first.resolveStoragePath(current.second);if(next.first===current.first && next.second==current.second)return current;current=next }
    throw IoLimitException("Storage view nesting exceeds 32 levels")
}

/** An immutable namespace view. Mount services are borrowed; independently opened resources retain
 * their normal ownership. Paths use segment boundaries, never string-prefix aliasing. */
public class MountedFileSystem(mounts: Map<String, FileSystem>) : FileSystem() {
    private val mounts = mounts.toMap()
    init { require(mounts.isNotEmpty() && mounts.size <= 256); mounts.keys.forEach { storageSegments(it) } }
    private fun parent(path: String): Boolean = mounts.keys.any { it.isNotEmpty() && (path.isEmpty() || it.startsWith("$path/")) }
    private fun route(path: String): Pair<FileSystem, String> {
        storageSegments(path)
        val prefix = mounts.keys.filter { it.isEmpty() || path == it || path.startsWith("$it/") }.maxByOrNull { it.length }
            ?: throw IoException("No file system is mounted at $path")
        return mounts.getValue(prefix) to if (prefix.isEmpty()) path else path.removePrefix(prefix).removePrefix("/")
    }
    override fun resolveStoragePath(path: String): Pair<FileSystem,String> = writable(path)
    private fun writable(path: String): Pair<FileSystem, String> {
        storageSegments(path, false)
        if (path in mounts || parent(path)) throw IoException("A mount point cannot be overwritten or deleted")
        return route(path)
    }
    override suspend fun openRead(path: String): RandomAccessSource { val (fs,p) = writable(path); return fs.openRead(p) }
    override suspend fun openWrite(path: String, mode: FileWriteMode): RandomAccessSink { val (fs,p) = writable(path); return fs.openWrite(p,mode) }
    override suspend fun atomicWrite(path: String, bytes: ByteArray) { val (fs,p) = writable(path); fs.atomicWrite(p,bytes) }
    override suspend fun exclusiveLease(path: String): IoResource { val (fs,p) = writable(path); return fs.exclusiveLease(p) }
    override suspend fun info(path: String): FileInfo? {
        storageSegments(path)
        if (path.isEmpty() || path in mounts || parent(path)) return FileInfo(FileKind.Directory)
        val (fs,p) = route(path); return fs.info(p)
    }
    override suspend fun createDirectories(path: String) {
        storageSegments(path); if (path.isEmpty() || parent(path) || path in mounts) return
        val (fs,p) = route(path); fs.createDirectories(p)
    }
    override suspend fun delete(path: String): Boolean { val (fs,p) = writable(path); return fs.delete(p) }
    override suspend fun openDirectory(path: String): DirectoryReader {
        storageSegments(path)
        val children = mounts.keys.mapNotNull { key ->
            val relative = if (path.isEmpty()) key else if (key.startsWith("$path/")) key.removePrefix("$path/") else return@mapNotNull null
            relative.substringBefore('/').takeIf { it.isNotEmpty() }
        }.toSet()
        val routed = try { route(path) } catch (error: IoException) { if (children.isEmpty()) throw error; null }
        val delegate = routed?.let { (fs,p) ->
            val info=fs.info(p)
            if(info?.kind==FileKind.Directory)fs.openDirectory(p)
            else if(children.isNotEmpty())null else throw IoException("Directory does not exist")
        }
        return object : DirectoryReader {
            private val lock=Mutex()
            private var closed = false
            private val added = children.iterator()
            override suspend fun next(): DirectoryEntry? = lock.withLock {
                check(!closed)
                if (added.hasNext()) return@withLock DirectoryEntry(added.next(), FileKind.Directory)
                while (true) { val entry = delegate?.next() ?: return@withLock null; if (entry.name !in children) return@withLock entry }
                @Suppress("UNREACHABLE_CODE") null
            }
            override suspend fun close() { withContext(NonCancellable) { lock.withLock { if (!closed) { closed = true; delegate?.close() } } } }
        }
    }
}

/** Borrows one service and exposes only portable paths below an existing directory. */
public fun FileSystem.subtree(path: String): FileSystem {
    storageSegments(path); if (path.isEmpty()) return this
    val owner = this
    fun child(value: String): String { storageSegments(value); return if(value.isEmpty()) path else "$path/$value" }
    return object : FileSystem() {
        override fun resolveStoragePath(path: String): Pair<FileSystem,String> { storageSegments(path,false);return owner to child(path) }
        override suspend fun openRead(path: String): RandomAccessSource { storageSegments(path,false); return owner.openRead(child(path)) }
        override suspend fun openWrite(path: String, mode: FileWriteMode): RandomAccessSink { storageSegments(path,false); return owner.openWrite(child(path),mode) }
        override suspend fun atomicWrite(path: String, bytes: ByteArray) { storageSegments(path,false); owner.atomicWrite(child(path),bytes) }
        override suspend fun exclusiveLease(path: String): IoResource { storageSegments(path,false); return owner.exclusiveLease(child(path)) }
        override suspend fun info(path: String): FileInfo? = owner.info(child(path))
        override suspend fun createDirectories(path: String) { owner.createDirectories(child(path)) }
        override suspend fun openDirectory(path: String): DirectoryReader = owner.openDirectory(child(path))
        override suspend fun delete(path: String): Boolean { storageSegments(path,false); return owner.delete(child(path)) }
    }
}
