package com.mcal.assets

import com.mcal.io.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.kotlincrypto.hash.sha2.SHA256

/** Hash-verified records make partial writes cache misses. Operations are serialized per loader. */
private val diskLock = Mutex()
internal class AssetDiskCache(private val files: FileSystem, namespace: String, private val limits: AssetLimits) {
    private val directory = "nativekit-assets/" + hash(namespace.encodeToByteArray())
    private val lock = diskLock
    private val recent = linkedMapOf<String, Unit>()
    private val prefix = byteArrayOf(78, 75, 65, 49)
    private val headerSize = 44
    private fun path(key: String) = directory + "/" + key + ".bin"

    suspend fun read(key: String): AssetBytes? = lock.withLock {
        if (limits.diskCacheBytes == 0L || files.info(path(key)) == null) return@withLock null
        val value = files.openRead(path(key)).use { file ->
            val size = file.size()
            if (size < headerSize || size > limits.maximumAssetBytes.toLong() + headerSize) return@use null
            val bytes = ByteArray(size.toInt())
            var offset = 0
            while (offset < bytes.size) {
                val count = file.readAt(offset.toLong(), bytes, offset, bytes.size - offset)
                if (count !in 1..bytes.size - offset) return@use null
                offset += count
            }
            if (!bytes.copyOfRange(0, 4).contentEquals(prefix)) return@use null
            var length = 0L
            for (i in 0 until 8) length = length or ((bytes[4 + i].toLong() and 255) shl (i * 8))
            if (length != bytes.size.toLong() - headerSize) return@use null
            val data = bytes.copyOfRange(headerSize, bytes.size)
            if (!SHA256().digest(data).contentEquals(bytes.copyOfRange(12, headerSize))) return@use null
            AssetBytes(data)
        }
        if (value == null) files.delete(path(key)) else touch(key)
        value
    }
    suspend fun write(key: String, value: AssetBytes) = lock.withLock {
        val total = value.size.toLong() + headerSize
        if (limits.diskCacheBytes == 0L || total > limits.diskCacheBytes) return@withLock
        files.createDirectories(directory)
        val entries = files.list(directory, maximumEntries = 4096)
            .filter { it.kind == FileKind.File && it.name.matches(Regex("[0-9a-f]{64}\\.bin")) }
        var used = 0L
        val sizes = linkedMapOf<String, Long>()
        for (entry in entries) {
            val name = entry.name.removeSuffix(".bin")
            val size = files.info(path(name))?.size ?: continue
            if (name != key) { sizes[name] = size; used += size }
        }
        // Unknown entries after a restart are evicted before entries touched in this loader.
        val candidates = sizes.keys.sortedWith(compareBy<String> { recent.containsKey(it) }.thenBy { recent.keys.indexOf(it) })
        var removed = 0
        for (candidate in candidates) {
            if (used + total <= limits.diskCacheBytes && sizes.size - removed < 4095) break
            if (files.delete(path(candidate))) used -= sizes.getValue(candidate)
            removed++
            recent.remove(candidate)
        }
        if (used + total > limits.diskCacheBytes) return@withLock
        val data = value.copy()
        val header = ByteArray(headerSize)
        prefix.copyInto(header)
        for (i in 0 until 8) header[4 + i] = (data.size.toLong() ushr (8 * i)).toByte()
        SHA256().digest(data).copyInto(header, 12)
        files.openWrite(path(key)).use { file ->
            file.writeAt(0, ByteArray(headerSize))
            file.writeAt(headerSize.toLong(), data)
            file.flush()
            file.writeAt(0, header)
            file.flush()
        }
        touch(key)
    }
    suspend fun remove(key: String) = lock.withLock {
        recent.remove(key)
        if (limits.diskCacheBytes != 0L && files.info(directory) != null) files.delete(path(key))
        Unit
    }
    suspend fun clear() = lock.withLock {
        recent.clear()
        if (files.info(directory) == null) return@withLock
        files.list(directory, maximumEntries = 4096).forEach { entry ->
            if (entry.kind == FileKind.File && entry.name.matches(Regex("[0-9a-f]{64}\\.bin"))) files.delete(directory + "/" + entry.name)
        }
    }
    private fun touch(key: String) { recent.remove(key); recent[key] = Unit }
}
