package com.mcal.zip

import com.mcal.io.IoResource
import com.mcal.io.Source
import com.mcal.io.RandomAccessSource
import com.mcal.io.Sink

public data class ZipLimits(
    public val entries: Int = 10_000,
    public val nameBytes: Int = 4096,
    public val retainedNameBytes: Int = 4 * 1024 * 1024,
    public val metadataReadBytes: Long = 64L * 1024 * 1024,
    public val archiveBytes: Long = 16L * 1024 * 1024 * 1024,
    public val entryBytes: Long = 4L * 1024 * 1024 * 1024,
    public val totalBytes: Long = 8L * 1024 * 1024 * 1024,
) {
    init {
        require(entries >= 0 && nameBytes >= 0 && retainedNameBytes >= 0 &&
            metadataReadBytes >= 0 && archiveBytes >= 0 && entryBytes >= 0 && totalBytes >= 0)
    }
}
public enum class ZipEntryKind { File, Directory, Symlink }
public enum class ZipCompression { Stored, Deflated }
public class ZipException(public val status: Int, message: String) : IllegalStateException(message)

public data class ZipEntry(
    public val index: Int,
    public val name: String,
    /** A conservative portable path. Extraction must also enforce a root and symlink policy. */
    public val safeName: String?,
    public val kind: ZipEntryKind,
    public val size: Long,
    public val compressedSize: Long,
    public val crc32: UInt,
    /** ZIP method number. Reading supports Stored (0) and Deflated (8). */
    public val compression: Int,
    public val encrypted: Boolean,
)
public interface ZipEntrySource : Source {
    public val entry: ZipEntry
    /** True only after a successful EOF read checked the size, compressed size and CRC. */
    public val verified: Boolean
}
public interface ZipArchive : IoResource {
    public val entries: List<ZipEntry>
    public suspend fun openEntry(index: Int): ZipEntrySource
}
/** Forward-only output. Call finish explicitly; close without finish aborts construction. */
public interface ZipArchiveWriter : IoResource {
    /** Borrows source until this call returns. Source failures make this writer terminal. */
    public suspend fun addFile(name: String, source: Source, compression: ZipCompression = ZipCompression.Deflated)
    public suspend fun addDirectory(name: String)
    /** Writes the directory and flushes output. Success is required before using the archive. */
    public suspend fun finish()
}

/** Platform-independent archive service. Drivers and worker selection are internal. */
public interface ZipRuntime : IoResource {
    /** Transfers source ownership, including on failure, unless closeSource=false. */
    public suspend fun openArchive(source: RandomAccessSource, limits: ZipLimits = ZipLimits(), closeSource: Boolean = true): ZipArchive
    /** Transfers destination ownership, including on failure, unless closeSink=false. */
    public suspend fun createArchive(destination: Sink, limits: ZipLimits = ZipLimits(), closeSink: Boolean = true): ZipArchiveWriter
    public companion object {
        public suspend fun open(): ZipRuntime = platformZipRuntime()
    }
}
internal expect suspend fun platformZipRuntime(): ZipRuntime
