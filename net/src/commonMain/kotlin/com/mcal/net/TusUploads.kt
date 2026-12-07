package com.mcal.net

import com.mcal.io.*
import kotlin.io.encoding.Base64
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import org.kotlincrypto.hash.sha2.SHA256

public data class TusUploadOptions(
    public val chunkSize: Int = 1024 * 1024,
    public val maximumBytes: Long = Long.MAX_VALUE,
    /** Includes discovery, creation, HEAD and PATCH requests; a retry starts a new budget. */
    public val maximumRequests: Int = 4096,
) {
    init { require(chunkSize in 1024..16 * 1024 * 1024 && maximumBytes >= 0 && maximumRequests in 1..100_000) }
}
/** Counts server-confirmed bytes, rather than bytes queued to the network. */
public data class TusUploadProgress(public val uploadedBytes: Long, public val totalBytes: Long, public val resumedFrom: Long)
public data class TusUploadResult(public val url: String, public val bytes: Long, public val resumedFrom: Long)

/**
 * tus 1.0 core + creation client with persistent resume state. Borrows [client] and [files].
 * The server must implement tus; an ordinary POST endpoint cannot provide resumable uploads.
 * Keeps one source open for the operation; callers must keep its contents immutable throughout.
 * SHA-256 detects source replacement between calls. After failure/cancellation, a new instance
 * queries the server's offset before sending more data, including a partially accepted chunk.
 * No network retries or remote deletion are implicit. Separate instances/processes must not
 * operate on the same endpoint/path concurrently. Checkpoints may contain a private upload URL;
 * use an application-private filesystem. Authentication headers are never persisted.
 */
public class TusUploads(private val client: HttpClient, private val files: FileSystem) {
    private val lock = SynchronizedObject()
    private val active = mutableSetOf<String>()

    public suspend fun upload(creationUrl: String, path: String, headers: HttpHeaders = HttpHeaders(),
        options: TusUploadOptions = TusUploadOptions(), progress: (TusUploadProgress) -> Unit = {}): TusUploadResult {
        val endpoint = UploadUrl.parse(creationUrl)
        require(headers.entries.none { it.first.lowercase().startsWith("upload-") ||
            it.first.equals("tus-resumable", true) || it.first.equals("content-type", true) || it.first.equals("tus-version", true) }) {
            "Upload protocol headers are SDK-controlled"
        }
        HttpRequest(endpoint.toString(), headers = headers)
        return withTarget(endpoint.toString(), path) {
            files.openRead(path).use { source ->
                val size = source.size()
                if (size > options.maximumBytes) throw IoLimitException("Upload exceeds its byte limit")
                val digest = fingerprint(source, size)
                transfer(endpoint, path, source, size, digest, headers, options, progress)
            }
        }
    }

    /** Discards only local resume state. Does not delete the source file or remote upload. */
    public suspend fun reset(creationUrl: String, path: String): Unit =
        withTarget(UploadUrl.parse(creationUrl).toString(), path) { files.delete(statePath(UploadUrl.parse(creationUrl).toString(), path)); Unit }

    private suspend fun <T> withTarget(endpoint: String, path: String, block: suspend () -> T): T {
        require(path.isNotEmpty() && path.split('/').none { it.isEmpty() || it == "." || it == ".." } &&
            !path.substringBefore('/').equals(uploadDirectory, true)) { "Expected an upload source outside SDK metadata" }
        val key = endpoint + '\u0000' + path.lowercase()
        synchronized(lock) { if (!active.add(key)) throw NetworkException(NetworkFailure.Limit, "This upload is already active") }
        try { return block() } finally { synchronized(lock) { active.remove(key) } }
    }

    private suspend fun transfer(endpoint: UploadUrl, path: String, source: RandomAccessSource, size: Long, digest: String,
        headers: HttpHeaders, options: TusUploadOptions, progress: (TusUploadProgress) -> Unit): TusUploadResult {
        var requests = 0
        suspend fun request(url: String, method: String, extra: List<Pair<String, String>> = emptyList(), body: HttpBody? = null): HttpResponse {
            currentCoroutineContext().ensureActive()
            if (requests >= options.maximumRequests) throw NetworkException(NetworkFailure.Limit, "Upload exceeded its request limit; resume state is preserved")
            requests++
            return client.execute(HttpRequest(url, method, HttpHeaders(headers.entries + ("Tus-Resumable" to "1.0.0") + extra),
                body, redirectPolicy = HttpRedirectPolicy.Reject))
        }
        val metadata = "nativekit_sha256 $digest"
        request(endpoint.toString(), "OPTIONS").use { response ->
            if (response.status !in listOf(200, 204)) throw HttpStatusException(response.status)
            if ("1.0.0" !in response.headers.tokens("Tus-Version")) throw NetworkException(NetworkFailure.Unsupported, "Server does not support tus 1.0.0")
            if ("creation" !in response.headers.tokens("Tus-Extension")) throw NetworkException(NetworkFailure.Unsupported, "Server does not support tus creation")
            val maximum = response.headers.uploadSingle("Tus-Max-Size")?.let { uploadDecimal(it) }
            if (maximum != null && size > maximum) throw IoLimitException("Upload exceeds the server's size limit")
        }
        val saved = readState(endpoint, path)
        var resource = saved?.takeIf { it.size == size && it.digest == digest }?.url
        var position: Long? = null
        var resumedFrom = 0L
        if (resource != null) {
            request(resource, "HEAD").use { response ->
                if (response.status == 404 || response.status == 410) resource = null
                else {
                    position = offset(response, size, metadata)
                    resumedFrom = checkNotNull(position)
                }
            }
        }
        while (true) {
            currentCoroutineContext().ensureActive()
            if (source.size() != size) throw IoException("Upload source changed during transfer")
            if (resource == null) {
                request(endpoint.toString(), "POST", listOf("Upload-Length" to size.toString(), "Upload-Metadata" to metadata), HttpBody.bytes(ByteArray(0))).use { response ->
                    if (response.status != 201) throw HttpStatusException(response.status)
                    response.headers.requireTus()
                    val location = response.headers.uploadSingle("Location") ?: throw invalidUpload("Missing upload Location")
                    val resolved = try { endpoint.resolve(location).toString() }
                        catch (error: IllegalArgumentException) { throw NetworkException(NetworkFailure.Redirect, "Unsafe upload Location", error) }
                    saveState(endpoint.toString(), path, size, digest, resolved)
                    resource = resolved; position = 0; resumedFrom = 0
                }
            }
            val url = checkNotNull(resource)
            val start = checkNotNull(position)
            progress(TusUploadProgress(start, size, resumedFrom))
            if (start == size) return TusUploadResult(url, size, resumedFrom)
            val count = minOf(options.chunkSize.toLong(), size - start)
            var resync = false
            request(url, "PATCH", listOf("Content-Type" to "application/offset+octet-stream", "Upload-Offset" to start.toString()),
                HttpBody.range(source, start, count)).use { response ->
                if (response.status == 409) resync = true
                else if (response.status == 404 || response.status == 410) { resource = null; position = null }
                else {
                    if (response.status != 204) throw HttpStatusException(response.status)
                    response.headers.requireTus()
                    val end = response.headers.uploadSingle("Upload-Offset")?.let(::uploadDecimal) ?: throw invalidUpload("Missing upload offset")
                    if (end != start + count) throw invalidUpload("Upload acknowledgement has an unexpected offset")
                    position = end
                }
            }
            if (resync) request(url, "HEAD").use { response ->
                if (response.status == 404 || response.status == 410) { resource = null; position = null }
                else position = offset(response, size, metadata)
            }
        }
    }

    private fun offset(response: HttpResponse, size: Long, metadata: String): Long {
        if (response.status != 200 && response.status != 204) throw HttpStatusException(response.status)
        response.headers.requireTus()
        if (response.headers.uploadSingle("Upload-Length")?.let(::uploadDecimal) != size) throw invalidUpload("Remote upload length changed")
        if (response.headers.uploadSingle("Upload-Metadata") != metadata) throw invalidUpload("Remote upload fingerprint changed or is hidden")
        return (response.headers.uploadSingle("Upload-Offset")?.let(::uploadDecimal) ?: throw invalidUpload("Missing upload offset"))
            .also { if (it > size) throw invalidUpload("Remote upload offset exceeds the source size") }
    }

    private suspend fun readState(endpoint: UploadUrl, path: String): UploadState? {
        val state = statePath(endpoint.toString(), path)
        if (files.info(state) == null) return null
        val bytes = files.openRead(state).source().use { it.readByteArray(maximumUploadStateBytes) }
        return try {
            val value = Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)).jsonObject
            require(value.getValue("version").jsonPrimitive.int == 1)
            require(value.getValue("path").jsonPrimitive.content == path && value.getValue("endpoint").jsonPrimitive.content == endpoint.toString())
            val size = value.getValue("size").jsonPrimitive.long.also { require(it >= 0) }
            val digest = value.getValue("sha256").jsonPrimitive.content.also { require(Base64.decode(it).size == 32) }
            val url = value.getValue("url").jsonPrimitive.content
            require(endpoint.resolve(url).toString() == url)
            UploadState(size, digest, url)
        } catch (error: Exception) { throw IoException("Invalid upload checkpoint; reset it explicitly", error) }
    }

    private suspend fun saveState(endpoint: String, path: String, size: Long, digest: String, url: String) {
        val bytes = buildJsonObject {
            put("version", 1); put("endpoint", endpoint); put("path", path); put("size", size); put("sha256", digest); put("url", url)
        }.toString().encodeToByteArray()
        if (bytes.size > maximumUploadStateBytes) throw IoLimitException("Upload checkpoint exceeds its metadata limit")
        files.createDirectories(uploadDirectory)
        files.openWrite(statePath(endpoint, path)).use { it.writeAt(0, bytes) }
    }
}

private data class UploadState(val size: Long, val digest: String, val url: String)
private const val uploadDirectory = ".nativekit-http-uploads"
private const val maximumUploadStateBytes = 256 * 1024
private fun statePath(endpoint: String, path: String): String = "$uploadDirectory/${SHA256().digest((endpoint + '\u0000' + path).encodeToByteArray()).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }}.json"
private suspend fun fingerprint(source: RandomAccessSource, size: Long): String {
    val hash = SHA256()
    val buffer = ByteArray(64 * 1024)
    var position = 0L
    while (position < size) {
        currentCoroutineContext().ensureActive()
        val count = source.readAt(position, buffer, 0, minOf(buffer.size.toLong(), size - position).toInt())
        if (count !in 1..minOf(buffer.size.toLong(), size - position).toInt()) throw IoException("Upload source ended before its declared size")
        hash.update(buffer, 0, count); position += count
    }
    if (source.size() != size) throw IoException("Upload source changed while fingerprinting")
    return Base64.encode(hash.digest())
}
private fun invalidUpload(message: String) = NetworkException(NetworkFailure.Transport, message)
private fun HttpHeaders.uploadSingle(name: String): String? {
    val values = getAll(name)
    if (values.size > 1) throw invalidUpload("Repeated $name response header")
    return values.firstOrNull()?.trim()
}
private fun HttpHeaders.tokens(name: String): List<String> = uploadSingle(name)?.split(',')?.map { it.trim() } ?: emptyList()
private fun HttpHeaders.requireTus() { if (uploadSingle("Tus-Resumable") != "1.0.0") throw invalidUpload("Invalid or hidden tus protocol version") }
private fun uploadDecimal(value: String): Long = value.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }?.toLongOrNull()
    ?: throw invalidUpload("Invalid upload length or offset")
