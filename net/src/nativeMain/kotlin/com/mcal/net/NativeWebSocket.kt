package com.mcal.net

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class NativeWebSocket(
    private val client: NativeHttpClient,
    private val id: ULong,
    private val maximumMessageBytes: Int,
    private val lease: ResponseLease,
) : WebSocket {
    private val abi get() = client.abi.sockets
    private val completion = atomic<CompletableDeferred<Unit>?>(null)
    private val negotiated = atomic<NativeWebSocketHead?>(null)
    private val closing = atomic<WebSocketCloseInfo?>(null)
    private val mutableState = MutableStateFlow(WebSocketState.Connecting)
    override val state: StateFlow<WebSocketState> = mutableState.asStateFlow()
    override val protocol: String? get() = negotiated.value?.protocol
    override val responseHeaders: HttpHeaders? get() = negotiated.value?.headers
    override val closeInfo: WebSocketCloseInfo? get() = closing.value
    private val readLock = Mutex()
    private val writeLock = Mutex()
    // Construct under ClientLifetime.create, before the resource can be closed by its parent.
    private val observer = client.scope.launch(start = CoroutineStart.LAZY) {
        while (isActive) {
            val previous = client.pulse.value
            updateState()
            if (abi.finished(id)) { updateState(); break }
            client.pulse.changed(previous)
        }
    }

    suspend fun awaitOpen() {
        while (true) {
            val generation = client.pulse.value
            currentCoroutineContext().ensureActive()
            if (completion.value != null) throw closed()
            abi.head(id)?.let {
                negotiated.value = it
                updateState()
                observer.start()
                return
            }
            client.pulse.changed(generation)
        }
    }
    private fun updateState() {
        val next = abi.state(id)
        closing.value = abi.closeInfo(id)
        mutableState.value = next
    }
    override suspend fun send(message: WebSocketMessage) {
        try {
            writeLock.withLock {
                if (completion.value != null) throw closed()
                if (message is WebSocketMessage.Text && message.text.length > maximumMessageBytes)
                    throw NetworkException(NetworkFailure.Limit, "WebSocket message exceeds its byte limit")
                val bytes = message.encoded()
                val kind = if (message is WebSocketMessage.Text) 1 else 2
                while (true) {
                    val generation = client.pulse.value
                    currentCoroutineContext().ensureActive()
                    if (completion.value != null) throw closed()
                    if (abi.send(id, kind, bytes)) break
                    client.pulse.changed(generation)
                }
                while (true) {
                    val generation = client.pulse.value
                    currentCoroutineContext().ensureActive()
                    if (completion.value != null) throw closed()
                    if (abi.sent(id)) return@withLock
                    client.pulse.changed(generation)
                }
            }
        } catch (error: CancellationException) {
            cancelOperation(error)
            throw error
        }
    }
    override suspend fun receive(): WebSocketMessage? {
        try {
            return readLock.withLock {
                while (true) {
                    val generation = client.pulse.value
                    currentCoroutineContext().ensureActive()
                    if (completion.value != null) throw closed()
                    val finished = abi.finished(id)
                    val info = abi.messageInfo(id)
                    if (info != null) {
                        val bytes = abi.read(id, info.length)
                        return@withLock if (info.kind == 1) WebSocketMessage.Text(bytes.decodeToString(throwOnInvalidSequence = true))
                            else WebSocketMessage.Binary(bytes)
                    }
                    if (finished) return@withLock null
                    client.pulse.changed(generation)
                }
                @Suppress("UNREACHABLE_CODE") null
            }
        } catch (error: CancellationException) {
            cancelOperation(error)
            throw error
        }
    }
    private suspend fun cancelOperation(error: Throwable) = withContext(NonCancellable) {
        try { abortAndJoin() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
    }
    suspend fun abortAndJoin() { dispose(1000, "", true) }
    override suspend fun closeAndJoin() { close() }
    override suspend fun close(code: Int, reason: String) {
        validateWebSocketClose(code, reason)
        dispose(code, reason, client.lifetime.isClosing)
    }
    private suspend fun dispose(code: Int, reason: String, abort: Boolean) = withContext(NonCancellable) {
        val done = CompletableDeferred<Unit>()
        if (!completion.compareAndSet(null, done)) { checkNotNull(completion.value).await(); return@withContext }
        try {
            if (abort) abi.abort(id) else abi.close(id, code, reason)
            client.pulse.signal()
            observer.cancelAndJoin()
            readLock.withLock {
                writeLock.withLock {
                    while (true) {
                        val generation = client.pulse.value
                        if (abi.finished(id)) break
                        client.pulse.changed(generation)
                    }
                    updateState()
                    check(abi.release(id)) { "Finished WebSocket was not released" }
                }
            }
            done.complete(Unit)
        } catch (error: Throwable) { done.completeExceptionally(error) }
        finally { client.lifetime.retire(this@NativeWebSocket); lease.release() }
        done.await()
    }
}
