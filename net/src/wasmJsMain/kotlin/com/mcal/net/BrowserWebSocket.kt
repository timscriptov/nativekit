@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
package com.mcal.net

import kotlin.js.*
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import org.khronos.webgl.*

internal class BrowserWebSocket(private val client: BrowserHttpClient, request: WebSocketRequest,
    private val options: WebSocketOptions, private val lease: ResponseLease) : WebSocket {
    private val completion = atomic<CompletableDeferred<Unit>?>(null)
    private val mutableState = MutableStateFlow(WebSocketState.Connecting)
    override val state: StateFlow<WebSocketState> = mutableState.asStateFlow()
    override var protocol: String? = null
        private set
    override val responseHeaders: HttpHeaders? = null
    override var closeInfo: WebSocketCloseInfo? = null
        private set
    private val readLock = Mutex()
    private val writeLock = Mutex()
    private val exchange = browserWebSocketExchange(request.url, buildJsonArray { request.protocols.forEach { add(it) } }.toString(),
        options.maximumMessageBytes, options.maximumQueuedMessages, options.openTimeoutMillis.toDouble(),
        options.writeTimeoutMillis.toDouble(), options.closeTimeoutMillis.toDouble(), ::updateState)
    private fun updateState() {
        closeInfo = exchange.closeInfo()?.let {
            val value = Json.parseToJsonElement(it).jsonObject
            WebSocketCloseInfo(value.getValue("code").jsonPrimitive.int, value.getValue("reason").jsonPrimitive.content,
                value.getValue("wasClean").jsonPrimitive.boolean)
        }
        mutableState.value = when (exchange.state()) {
            0 -> WebSocketState.Connecting
            1 -> WebSocketState.Open
            2 -> WebSocketState.Closing
            3 -> WebSocketState.Closed
            else -> WebSocketState.Failed
        }
    }
    suspend fun awaitOpen() {
        val result = exchange.open().await()
        updateState(); checkResult(result)
        protocol = result.protocol?.takeIf { it.isNotEmpty() }
    }
    override suspend fun send(message: WebSocketMessage) {
        try {
            writeLock.withLock {
                currentCoroutineContext().ensureActive()
                if (completion.value != null) throw closed()
                if (message is WebSocketMessage.Text && message.text.length > options.maximumMessageBytes)
                    throw NetworkException(NetworkFailure.Limit, "WebSocket message exceeds its byte limit")
                val bytes = message.encoded()
                if (bytes.size > options.maximumMessageBytes) throw NetworkException(NetworkFailure.Limit, "WebSocket message exceeds its byte limit")
                val buffer = Int8Array(bytes.size).also { target -> bytes.forEachIndexed { index, value -> target[index] = value } }
                checkResult(exchange.send(if (message is WebSocketMessage.Text) 1 else 2, buffer).await())
            }
        } catch (error: CancellationException) { cancelOperation(error); throw error }
    }
    override suspend fun receive(): WebSocketMessage? {
        try {
            return readLock.withLock {
                currentCoroutineContext().ensureActive()
                if (completion.value != null) throw closed()
                val result = exchange.read().await()
                checkResult(result)
                when {
                    result.done -> null
                    result.text != null -> WebSocketMessage.Text(checkNotNull(result.text))
                    else -> {
                        val bytes = checkNotNull(result.bytes)
                        WebSocketMessage.Binary(ByteArray(bytes.length) { bytes[it] })
                    }
                }
            }
        } catch (error: CancellationException) { cancelOperation(error); throw error }
    }
    private suspend fun cancelOperation(error: Throwable) = withContext(NonCancellable) {
        try { abortAndJoin() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
    }
    suspend fun abortAndJoin() { dispose(1000, "", true) }
    override suspend fun close(code: Int, reason: String) {
        validateWebSocketClose(code, reason)
        dispose(code, reason, client.lifetime.isClosing)
    }
    private suspend fun dispose(code: Int, reason: String, abort: Boolean) = withContext(NonCancellable) {
        val done = CompletableDeferred<Unit>()
        if (!completion.compareAndSet(null, done)) { checkNotNull(completion.value).await(); return@withContext }
        try {
            val pending = if (abort) { exchange.abort(); null } else exchange.close(code, reason)
            readLock.withLock { writeLock.withLock { pending?.await(); updateState() } }
            done.complete(Unit)
        } catch (error: Throwable) { done.completeExceptionally(error) }
        finally { client.lifetime.retire(this@BrowserWebSocket); lease.release() }
        done.await()
    }
}
private fun checkResult(result: BrowserSocketResult) {
    if (result.error != null) throw NetworkException(
        NetworkFailure.entries.firstOrNull { it.name == result.kind } ?: NetworkFailure.Transport,
        result.error ?: "Browser WebSocket failed")
}
