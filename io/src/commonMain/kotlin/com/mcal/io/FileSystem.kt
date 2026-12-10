package com.mcal.io

import kotlinx.coroutines.CancellationException

public enum class FileKind { File, Directory, SymbolicLink, Other }
public data class FileInfo(public val kind: FileKind, public val size: Long? = null)
public data class DirectoryEntry(public val name: String, public val kind: FileKind)

/** An owned, streaming directory cursor. Order is unspecified; concurrent changes may be visible. */
public interface DirectoryReader : IoResource {
    public suspend fun next(): DirectoryEntry?
}

public class StorageUnavailableException(message: String, cause: Throwable? = null) : IoException(message, cause)

/**
 * Application storage with portable relative paths. Empty paths denote the root, except for file
 * opens and deletion. This is a namespace, not a security boundary against other native code.
 * Open files and directory cursors belong to their caller, independently of this immutable service.
 */
public abstract class FileSystem internal constructor() {
    internal open fun resolveStoragePath(path: String): Pair<FileSystem,String> = this to path
    public abstract suspend fun openRead(path: String): RandomAccessSource
    /** Parent directories must already exist. OpenExisting never creates a missing file. */
    public abstract suspend fun openWrite(path: String, mode: FileWriteMode = FileWriteMode.CreateOrTruncate): RandomAccessSink
    /** Missing paths return null; access and I/O errors throw. Links are reported without following. */
    public abstract suspend fun info(path: String = ""): FileInfo?
    public abstract suspend fun createDirectories(path: String)
    public abstract suspend fun openDirectory(path: String = ""): DirectoryReader
    /** Deletes a file/link or an empty directory. Missing paths return false. Root deletion is rejected. */
    public abstract suspend fun delete(path: String): Boolean

    /** Atomically publishes bounded bytes at one path. Cancellation before publication leaves the
     * previous file unchanged; cancellation/error after the commit point can report an uncertain
     * outcome. Native drivers sync the file and containing directory (Windows write-through move).
     * Browser OPFS commits its transactional writer; creating a previously missing handle can
     * leave an empty entry after process death. Durable protocols must validate generations.
     * Browser durability/eviction policy still applies.
     */
    public open suspend fun atomicWrite(path: String, bytes: ByteArray) {
        throw StorageUnavailableException("Atomic writes are unavailable for this file system")
    }
    /** Cross-process/tab exclusive ownership of a stable lock-file path. Never delete or replace
     * that path while participants use it. Closing releases ownership; process death releases it.
     * Prefer withExclusiveLease for scoped ownership and typed reentry rejection.
     */
    public open suspend fun exclusiveLease(path: String): IoResource {
        throw StorageUnavailableException("Exclusive leases are unavailable for this file system")
    }

    public companion object {
        /**
         * Selects application data on the current OS, or origin-private storage in a browser.
         * The stable ID keeps applications separate on desktop and websites with several apps.
         * Android initialization is provided by the NativeKit application host.
         * Browser storage is subject to origin quotas/eviction and requires a secure context.
         */
        public suspend fun applicationData(applicationId: String): FileSystem {
            require(applicationId.length in 1..128 && applicationId.matches(Regex("[A-Za-z][A-Za-z0-9._-]*"))) {
                "A stable application ID is required"
            }
            storageSegments(applicationId, allowRoot = false)
            return applicationFileSystem(applicationId)
        }
    }
}

/** Bounded convenience collection; use openDirectory for arbitrarily large directories. */
public suspend fun FileSystem.list(path: String = "", maximumEntries: Int = 10_000): List<DirectoryEntry> {
    require(maximumEntries >= 0)
    return openDirectory(path).use { cursor ->
        val result = mutableListOf<DirectoryEntry>()
        while (true) {
            val entry = cursor.next() ?: break
            if (result.size == maximumEntries) throw IoLimitException("Directory exceeds $maximumEntries entries")
            result += entry
        }
        result
    }
}

internal expect suspend fun applicationFileSystem(applicationId: String): FileSystem

internal fun storageSegments(path: String, allowRoot: Boolean = true): List<String> {
    if (path.isEmpty()) { require(allowRoot) { "A file path is required" }; return emptyList() }
    try { path.encodeToByteArray(throwOnInvalidSequence = true) }
    catch (error: CharacterCodingException) { throw IllegalArgumentException("File paths must contain valid Unicode", error) }
    val segments = path.split('/')
    require(segments.all { segment ->
        segment.isNotEmpty() && segment != "." && segment != ".." &&
            segment.last() !in " ." && segment.none { it < ' ' || it in "\\<>:\"|?*" } &&
            segment.substringBefore('.').uppercase() !in reservedFileNames
    }) { "Expected a portable relative file path" }
    return segments
}

private val reservedFileNames = setOf("CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$") +
    ((1..9).map(Int::toString) + listOf("¹", "²", "³")).flatMap { listOf("COM$it", "LPT$it") }

internal suspend inline fun <T> storageOperation(operation: String, block: () -> T): T = try { block() }
catch (error: CancellationException) { throw error }
catch (error: IoException) { throw error }
catch (error: Throwable) { throw IoException("$operation failed", error) }
