package com.mcal.net

import com.mcal.io.*
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*

public data class HttpDownloadOptions(
    public val maximumBytes: Long = Long.MAX_VALUE,
    public val bufferSize: Int = 64 * 1024,
    public val maximumRequests: Int = 1024,
) {
    init { require(maximumBytes >= 0 && bufferSize in 1024..1024 * 1024 && maximumRequests in 1..100_000) }
}
public data class HttpDownloadProgress(public val downloadedBytes: Long, public val totalBytes: Long?, public val resumedFrom: Long)
public data class HttpDownloadResult(public val path: String, public val bytes: Long, public val resumedFrom: Long, public val etag: String?)
public class HttpStatusException(public val status: Int) : IoException("HTTP request returned status $status")

/**
 * Borrows a client and application filesystem. Partial bytes and validators survive a new instance.
 * The target is exclusively owned by the download until this call returns a result. Cancellation
 * commits the received prefix; the next call validates it with Range/If-Range and a strong ETag.
 * Separate downloader instances/processes must not write the same target concurrently.
 */
public class HttpDownloads(private val client: HttpClient, private val files: FileSystem) {
    private val lock = SynchronizedObject()
    private val active = mutableSetOf<String>()

    public suspend fun download(url: String, path: String, headers: HttpHeaders = HttpHeaders(),
        options: HttpDownloadOptions = HttpDownloadOptions(), progress: (HttpDownloadProgress) -> Unit = {}): HttpDownloadResult {
        HttpRequest(url, headers = headers)
        require(headers.entries.none { it.first.lowercase() in reservedDownloadHeaders }) { "Download range and representation headers are SDK-controlled" }
        return withTarget(path) { transfer(url, path, headers, options, progress) }
    }

    /** Explicitly deletes this target and its checkpoint, including a corrupt checkpoint. */
    public suspend fun reset(path: String) = withTarget(path) {
        files.delete(path)
        files.delete(checkpointPath(path))
        Unit
    }

    private suspend fun <T> withTarget(path: String, block: suspend () -> T): T {
        require(path.isNotEmpty() && path.split('/').none { it.isEmpty() || it == "." || it == ".." } &&
            !path.substringBefore('/').equals(checkpointDirectory, true)) { "Expected a download file path outside SDK metadata" }
        // Also serialize case aliases on filesystems where names are case insensitive.
        val key = path.lowercase()
        synchronized(lock) { if (!active.add(key)) throw NetworkException(NetworkFailure.Limit, "This download target is already active") }
        try { return block() } finally { synchronized(lock) { active.remove(key) } }
    }

    private suspend fun transfer(url: String, path: String, headers: HttpHeaders, options: HttpDownloadOptions,
        progress: (HttpDownloadProgress) -> Unit): HttpDownloadResult {
        var checkpoint = readCheckpoint(path)
        var position = fileSize(path) ?: 0L
        if (position != 0L && checkpoint == null) throw IoException("Existing target has no download checkpoint; reset it explicitly")
        if (position > options.maximumBytes) throw IoLimitException("Partial download exceeds its byte limit")
        var forceFresh = false
        var resumedFrom = if (position > 0 && checkpoint?.requestUrl == url && checkpoint.etag != null) position else 0L
        repeat(options.maximumRequests) {
            currentCoroutineContext().ensureActive()
            val saved = checkpoint
            val resume = !forceFresh && position > 0 && saved?.requestUrl == url && saved.etag != null
            val start = if (resume) position else 0L
            var requestHeaders = headers.plus("Range", "bytes=$start-")
            if (resume) requestHeaders = requestHeaders.plus("If-Range", checkNotNull(saved.etag))
            if (client.capabilities.rawResponseBodies) requestHeaders = requestHeaders.plus("Accept-Encoding", "identity")
            var restart = false
            client.execute(HttpRequest(url, headers = requestHeaders, rawResponse = client.capabilities.rawResponseBodies)).use { response ->
                val tag = strongEtag(response.headers.single("etag"))
                val unchanged = resume && response.url == saved.finalUrl && tag == saved.etag
                if (response.status == 416) {
                    val total = unsatisfiedLength(response.headers.single("content-range"))
                    if (total == 0L && start == 0L) {
                        checkpoint = Checkpoint(path, url, response.url, tag, 0)
                        begin(path, checkNotNull(checkpoint)); progress(HttpDownloadProgress(0, 0, 0))
                        return HttpDownloadResult(path, 0, 0, tag)
                    }
                    if (unchanged && total == start && (saved.total == null || saved.total == total)) {
                        progress(HttpDownloadProgress(start, total, resumedFrom))
                        return HttpDownloadResult(path, start, resumedFrom, tag)
                    }
                    if (start == 0L) throw invalidDownload("Server rejected the initial byte range")
                    restart = true
                    return@use
                }
                if (response.status !in listOf(200, 206)) throw HttpStatusException(response.status)
                val encoding = response.headers.single("content-encoding")
                if (encoding != null && !encoding.equals("identity", true))
                    throw invalidDownload("Byte-range downloads require an identity representation")
                if (response.headers.single("content-type")?.substringBefore(';')?.trim()?.equals("multipart/byteranges", true) == true)
                    throw invalidDownload("A single byte range was requested")
                val range = if (response.status == 206) byteRange(response.headers.single("content-range")) else null
                if (response.status == 206 && (range == null || range.start != start))
                    throw invalidDownload("Response byte range does not match the requested offset")
                if (response.status == 206 && resume && !unchanged) { restart = true; return@use }
                val total = range?.total ?: if (range == null) response.headers.contentLength() else if (unchanged) saved.total else null
                val remaining = range?.let { it.end - it.start + 1 } ?: response.headers.contentLength()
                if (range != null && response.headers.contentLength()?.let { it != remaining } == true)
                    throw invalidDownload("Content-Length disagrees with Content-Range")
                if (total != null && total > options.maximumBytes) throw IoLimitException("Download exceeds its byte limit")
                if (unchanged && saved.total != null && total != null && saved.total != total)
                    throw invalidDownload("The same entity tag described different resource lengths")
                if (range != null && total != null && range.end >= total) throw invalidDownload("Response range exceeds the known resource length")
                if (range != null && (total == null || range.end + 1 != total) && tag == null)
                    throw NetworkException(NetworkFailure.Unsupported, "Segmented downloads require a strong ETag")
                val append = response.status == 206 && resume
                val next = Checkpoint(path, url, response.url, tag, total)
                if (!append) {
                    // Never associate a new validator with old bytes, even if metadata writing fails.
                    begin(path, next); position = 0; resumedFrom = 0
                } else {
                    saveCheckpoint(next)
                }
                checkpoint = next
                files.openWrite(path, FileWriteMode.OpenExisting).use { output ->
                    if (output.size() != position) throw IoException("Download target changed while the request was in flight")
                    progress(HttpDownloadProgress(position, total, resumedFrom))
                    val bytes = ByteArray(options.bufferSize)
                    var received = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = response.body.read(bytes)
                        if (count == -1) break
                        if (count !in 1..bytes.size) throw invalidDownload("Response returned an invalid read count")
                        if (count > options.maximumBytes - position) throw IoLimitException("Download exceeds its byte limit")
                        if (remaining != null && count > remaining - received) throw invalidDownload("Response exceeds its declared byte range")
                        output.writeAt(position, bytes, 0, count)
                        position += count; received += count
                        progress(HttpDownloadProgress(position, total, resumedFrom))
                    }
                    if (remaining != null && received != remaining) throw invalidDownload("Response ended before its declared byte range")
                }
                if (range == null || total != null && position == total) {
                    saveCheckpoint(next.copy(total = position))
                    progress(HttpDownloadProgress(position, position, resumedFrom))
                    return HttpDownloadResult(path, position, resumedFrom, tag)
                }
            }
            forceFresh = restart
        }
        throw NetworkException(NetworkFailure.Limit, "Download exceeded its request limit; the received prefix is preserved")
    }

    private suspend fun fileSize(path: String): Long? = files.info(path)?.let {
        if (it.kind != FileKind.File || it.size == null) throw IoException("Download target must be a regular file")
        it.size
    }
    private suspend fun begin(path: String, checkpoint: Checkpoint) {
        path.substringBeforeLast('/', "").takeIf(String::isNotEmpty)?.let { files.createDirectories(it) }
        files.openWrite(path).use { it.resize(0) }
        saveCheckpoint(checkpoint)
    }
    private suspend fun readCheckpoint(path: String): Checkpoint? {
        val state = checkpointPath(path)
        if (files.info(state) == null) return null
        val bytes = files.openRead(state).source().use { it.readByteArray(maximumCheckpointBytes) }
        return try {
            val text = bytes.decodeToString(throwOnInvalidSequence = true)
            val value = Json.parseToJsonElement(text).jsonObject
            require(value.getValue("version").jsonPrimitive.int == 1)
            val target = value.getValue("target").jsonPrimitive.content
            require(target == path) { "Checkpoint target mismatch" }
            val tag = value["etag"]?.jsonPrimitive?.contentOrNull
            require(tag == null || strongEtag(tag) == tag)
            val totalValue = value["total"]
            val total = if (totalValue == null || totalValue == JsonNull) null
                else checkNotNull(totalValue.jsonPrimitive.longOrNull) { "Invalid checkpoint length" }
            require(total == null || total >= 0)
            Checkpoint(target, value.getValue("requestUrl").jsonPrimitive.content,
                value.getValue("finalUrl").jsonPrimitive.content, tag, total)
        } catch (error: Exception) { throw IoException("Invalid download checkpoint; reset the target explicitly", error) }
    }
    private suspend fun saveCheckpoint(checkpoint: Checkpoint) {
        val bytes = buildJsonObject {
            put("version", 1); put("target", checkpoint.path); put("requestUrl", checkpoint.requestUrl); put("finalUrl", checkpoint.finalUrl)
            put("etag", checkpoint.etag?.let(::JsonPrimitive) ?: JsonNull)
            put("total", checkpoint.total?.let(::JsonPrimitive) ?: JsonNull)
        }.toString().encodeToByteArray()
        if (bytes.size > maximumCheckpointBytes) throw IoLimitException("Download checkpoint exceeds its metadata limit")
        files.createDirectories(checkpointDirectory)
        files.openWrite(checkpointPath(checkpoint.path)).use { it.writeAt(0, bytes) }
    }
}

private data class Checkpoint(val path: String, val requestUrl: String, val finalUrl: String, val etag: String?, val total: Long?)
private data class ByteRange(val start: Long, val end: Long, val total: Long?)
private const val checkpointDirectory = ".nativekit-http-downloads"
private const val maximumCheckpointBytes = 256 * 1024
private val reservedDownloadHeaders = setOf("range", "if-range", "accept-encoding", "if-match", "if-none-match", "if-modified-since", "if-unmodified-since")
private fun invalidDownload(message: String) = NetworkException(NetworkFailure.Transport, message)
private fun checkpointPath(path: String): String {
    // A filename key, not an integrity/authentication hash. The record also verifies the exact path.
    var hash = 14695981039346656037uL
    path.encodeToByteArray().forEach { hash = (hash xor (it.toInt() and 255).toULong()) * 1099511628211uL }
    return "$checkpointDirectory/${hash.toString(16).padStart(16, '0')}.json"
}
private fun HttpHeaders.single(name: String): String? {
    val values = getAll(name)
    if (values.size > 1) throw invalidDownload("Repeated $name response header")
    return values.firstOrNull()?.trim()
}
private fun HttpHeaders.contentLength(): Long? {
    val values = getAll("content-length").flatMap { it.split(',') }.map { it.trim() }
    if (values.isEmpty()) return null
    val lengths = values.map { decimal(it) ?: throw invalidDownload("Invalid Content-Length") }
    if (lengths.distinct().size != 1) throw invalidDownload("Conflicting Content-Length values")
    return lengths.first()
}
private fun decimal(value: String): Long? = value.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }?.toLongOrNull()
private fun strongEtag(value: String?): String? = value?.takeIf {
    it.length >= 2 && it.first() == '"' && it.last() == '"' &&
        it.substring(1, it.lastIndex).all { c -> c.code == 33 || c.code in 35..126 || c.code in 128..255 }
}
private fun byteRange(value: String?): ByteRange? {
    val match = value?.let { Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+|\\*)", RegexOption.IGNORE_CASE).matchEntire(it) } ?: return null
    val start = decimal(match.groupValues[1]) ?: return null
    val end = decimal(match.groupValues[2]) ?: return null
    val total = if (match.groupValues[3] == "*") null else decimal(match.groupValues[3]) ?: return null
    if (end < start || end == Long.MAX_VALUE || total != null && total <= end) return null
    return ByteRange(start, end, total)
}
private fun unsatisfiedLength(value: String?): Long? = value?.let {
    Regex("bytes \\*/([0-9]+)", RegexOption.IGNORE_CASE).matchEntire(it)?.groupValues?.get(1)?.let(::decimal)
}
