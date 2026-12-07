@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.net

import com.mcal.io.Source
import kotlinx.atomicfu.atomic
import kotlinx.cinterop.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class NativePulse {
    private val generation = MutableStateFlow(0L)
    val value: Long get() = generation.value
    fun signal() { generation.update { it + 1 } }
    suspend fun changed(previous: Long) { generation.first { it != previous } }
}
private fun wakeNetwork(data: COpaquePointer?) { data?.asStableRef<NativePulse>()?.get()?.signal() }

internal actual suspend fun openPlatformHttpClient(options: HttpClientOptions): HttpClient {
    val library = openNetLibrary()
    var instance: NativeHttpClient? = null
    try {
        val abi = NativeNetAbi(library)
        instance = NativeHttpClient(abi, abi.create(options), options)
        instance.initialize()
        return instance
    } catch (error: Throwable) {
        withContext(NonCancellable) {
            try { instance?.closeAndJoin() ?: library.close() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
        }
        throw error
    }
}

internal class NativeHttpClient(val abi: NativeNetAbi, val id: ULong, options: HttpClientOptions) : HttpClient {
    override val capabilities = HttpCapabilities(true, true, true, true, true, true)
    override val webSocketCapabilities = WebSocketCapabilities(true, true, true, true)
    val lifetime = ClientLifetime(options.maximumOpenResponses)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val pulse = NativePulse()
    private val reference = StableRef.create(pulse)
    private var registered = false
    suspend fun initialize() {
        abi.setWake(id, staticCFunction(::wakeNetwork), reference.asCPointer()); registered = true
        while (true) {
            currentCoroutineContext().ensureActive()
            val generation = pulse.value
            when (abi.state(id)) {
                0 -> pulse.changed(generation)
                1 -> return
                4 -> throw abi.clientFailure(id)
                else -> throw closed()
            }
        }
    }
    override suspend fun execute(request: HttpRequest): HttpResponse = runRequest(lifetime, scope) { lease ->
        var prepared: PreparedBody? = null
        var call: NativeCall? = null
        try {
            prepared = request.body?.prepare()
            currentCoroutineContext().ensureActive()
            val body = prepared
            call = lifetime.create { NativeCall(this, abi.start(id, request, body?.length), body, lease) }
            call.startUpload()
            val head = call.awaitHead()
            HttpResponse(head.status, head.url, head.headers, call)
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                try { if (call != null) call.close() else prepared?.source?.close() }
                catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
            }
            throw error
        }
    }
    override suspend fun webSocket(request: WebSocketRequest, options: WebSocketOptions): WebSocket = runRequest(lifetime, scope) { lease ->
        var socket: NativeWebSocket? = null
        try {
            socket = lifetime.create { NativeWebSocket(this, abi.sockets.start(id, request, options), options.maximumMessageBytes, lease) }
            socket.awaitOpen()
            socket
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                try { socket?.abortAndJoin() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
            }
            throw error
        }
    }
    override suspend fun closeAndJoin() = lifetime.close(before = { scope.cancel(); abi.close(id); pulse.signal() }) {
        scope.coroutineContext[Job]?.join()
        while (true) {
            val generation = pulse.value
            if (abi.close(id)) break
            // The final wake is emitted immediately before the OS thread exits.
            if (!registered || abi.state(id) >= 3) delay(1) else pulse.changed(generation)
        }
        while (!abi.release(id)) delay(1)
        reference.dispose()
        abi.library.close()
    }
}

private class NativeCall(
    private val client: NativeHttpClient,
    private val id: ULong,
    private val prepared: PreparedBody?,
    private val lease: ResponseLease,
) : Source, HttpCallResource {
    private val completion = atomic<CompletableDeferred<Unit>?>(null)
    private val sourceClosed = atomic(false)
    private val uploadFailure = atomic<Throwable?>(null)
    private val readLock = Mutex()
    private var upload: Job? = null
    private val abi get() = client.abi
    fun startUpload() {
        if (prepared != null) upload = client.scope.launch { feed(prepared) }
    }
    private suspend fun closeSource() {
        if (sourceClosed.compareAndSet(false, true)) prepared?.source?.close()
    }
    private fun failed(error: Throwable) {
        uploadFailure.compareAndSet(null, error)
        runCatching { abi.cancel(id) }
        client.pulse.signal()
    }
    private suspend fun feed(body: PreparedBody) {
        try {
            val bytes = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = body.source.read(bytes)
                if (count == -1) break
                if (count !in 1..bytes.size) throw NetworkException(NetworkFailure.Transport, "Upload source returned an invalid read count")
                if (total > Long.MAX_VALUE - count || body.length?.let { total + count > it } == true)
                    throw NetworkException(NetworkFailure.InvalidRequest, "Upload exceeds its declared length")
                while (true) {
                    val generation = client.pulse.value
                    currentCoroutineContext().ensureActive()
                    val result = abi.write(id, bytes, 0, count)
                    if (result == count.toLong()) break
                    check(result == -1L) { "Invalid network write result" }
                    client.pulse.changed(generation)
                }
                total += count
            }
            if (body.length != null && total != body.length)
                throw NetworkException(NetworkFailure.InvalidRequest, "Upload ended before its declared length")
            abi.finish(id)
        } catch (error: Throwable) {
            if (completion.value == null) {
                val earlyResponse = error is NetworkException && error.kind in setOf(NetworkFailure.Closed, NetworkFailure.Cancelled) &&
                    runCatching { abi.head(id) != null }.getOrDefault(false)
                if (!earlyResponse && (error !is CancellationException || currentCoroutineContext().isActive)) failed(error)
            }
        } finally {
            withContext(NonCancellable) { try { closeSource() } catch (error: Throwable) { failed(error) } }
        }
    }
    suspend fun awaitHead(): NativeHead {
        while (true) {
            val generation = client.pulse.value
            currentCoroutineContext().ensureActive()
            if (completion.value != null) throw closed()
            uploadFailure.value?.let { throw it }
            abi.head(id)?.let { return it }
            client.pulse.changed(generation)
        }
    }
    override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int {
        require(offset >= 0 && length >= 0 && offset <= destination.size && length <= destination.size - offset)
        return readLock.withLock {
            if (completion.value != null) throw closed()
            if (length == 0) return@withLock 0
            while (true) {
                val generation = client.pulse.value
                currentCoroutineContext().ensureActive()
                if (completion.value != null) throw closed()
                uploadFailure.value?.let { throw it }
                val wanted = minOf(length, 64 * 1024)
                when (val count = abi.read(id, destination, offset, wanted)) {
                    -1L -> client.pulse.changed(generation)
                    0L -> return@withLock -1
                    else -> { check(count in 1..wanted.toLong()); return@withLock count.toInt() }
                }
            }
            @Suppress("UNREACHABLE_CODE") -1
        }
    }
    override suspend fun closeAndJoin() { close() }
    override suspend fun close() = withContext(NonCancellable) {
        val created = CompletableDeferred<Unit>()
        if (!completion.compareAndSet(null, created)) { checkNotNull(completion.value).await(); return@withContext }
        var failure: Throwable? = null
        suspend fun dispose(block: suspend () -> Unit) {
            try { block() } catch (error: Throwable) { if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error) }
        }
        dispose { abi.cancel(id) }; client.pulse.signal()
        dispose { upload?.cancelAndJoin() }
        dispose { closeSource() }
        dispose { uploadFailure.value?.let { throw it } }
        dispose {
            readLock.withLock {
                while (true) {
                    val generation = client.pulse.value
                    if (abi.finished(id)) break
                    client.pulse.changed(generation)
                }
                while (!abi.drop(id)) delay(1)
            }
        }
        client.lifetime.retire(this@NativeCall); lease.release()
        failure?.let { created.completeExceptionally(it) } ?: created.complete(Unit)
        created.await()
    }
}
