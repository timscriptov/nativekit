package com.mcal.net

import com.mcal.io.IoResource
import kotlinx.coroutines.flow.StateFlow

public data class WebSocketOptions(
    public val openTimeoutMillis: Long = 15_000,
    public val writeTimeoutMillis: Long = 15_000,
    public val closeTimeoutMillis: Long = 5_000,
    public val maximumMessageBytes: Int = 1024 * 1024,
    public val maximumQueuedMessages: Int = 4,
) {
    init {
        require(openTimeoutMillis > 0 && writeTimeoutMillis > 0 && closeTimeoutMillis > 0)
        require(maximumMessageBytes in 1..16 * 1024 * 1024 && maximumQueuedMessages in 1..64)
        require(maximumMessageBytes.toLong() * maximumQueuedMessages <= 64 * 1024 * 1024)
    }
}

public class WebSocketRequest(
    public val url: String,
    public val headers: HttpHeaders = HttpHeaders(),
    protocols: List<String> = emptyList(),
) {
    public val protocols: List<String> = protocols.toList()
    init {
        require(url.length <= 32 * 1024 && url.none { it.code <= 32 || it.code == 127 }) { "Invalid WebSocket URL" }
        require(url.substringBefore("://", "").lowercase() in setOf("ws", "wss")) { "Expected absolute ws or wss URL" }
        val authority = url.substringAfter("://").substringBefore('/').substringBefore('?')
        require(authority.isNotEmpty() && '@' !in authority && '#' !in url) { "WebSocket URL must have a host, without credentials or fragment" }
        require(this.protocols.size <= 32 && this.protocols.distinct().size == this.protocols.size &&
            this.protocols.all { it.length <= 256 && httpToken(it) }) { "Invalid WebSocket subprotocols" }
        require(headers.entries.none {
            val name = it.first.lowercase()
            name in setOf("host", "connection", "upgrade", "content-length", "transfer-encoding") || name.startsWith("sec-websocket-")
        }) { "WebSocket handshake framing is SDK-controlled" }
    }
}

public data class WebSocketCapabilities(
    public val customHeaders: Boolean,
    public val responseHeaders: Boolean,
    /** Native transport pauses reads; browsers close with Limit when the SDK queue fills. */
    public val receiveBackpressure: Boolean,
    public val upgradeStatus: Boolean,
)
public enum class WebSocketState { Connecting, Open, Closing, Closed, Failed }
public data class WebSocketCloseInfo(public val code: Int, public val reason: String, public val wasClean: Boolean)

public sealed class WebSocketMessage {
    public data class Text(public val text: String) : WebSocketMessage()
    /** Copies input, so a caller cannot change a queued message. */
    public class Binary(bytes: ByteArray) : WebSocketMessage() {
        internal val payload: ByteArray = bytes.copyOf()
        public val bytes: ByteArray get() = payload.copyOf()
    }
}

/**
 * Owned by the client. One receiver and one sender run at a time; each operation is serialized.
 * send awaits transport flush, not a peer acknowledgement. Cancelling send or receive closes
 * the socket to prevent an abandoned operation consuming a later message. No automatic reconnect
 * or replay is performed. Always close the resource, even after receive returns null.
 */
public interface WebSocket : IoResource {
    public val state: StateFlow<WebSocketState>
    public val protocol: String?
    /** Null when the platform does not expose handshake headers. */
    public val responseHeaders: HttpHeaders?
    public val closeInfo: WebSocketCloseInfo?
    public suspend fun send(message: WebSocketMessage)
    /** Drains queued messages before reporting failure; null means the peer closed normally. */
    public suspend fun receive(): WebSocketMessage?
    /** Waits for the bounded close handshake and releases SDK resources. */
    public suspend fun close(code: Int, reason: String = "")
    override suspend fun close() { close(1000) }
}

internal fun validateWebSocketClose(code: Int, reason: String) {
    require(code == 1000 || code in 3000..4999) { "Invalid portable WebSocket close code" }
    require(reason.encodeToByteArray().size <= 123) { "WebSocket close reason exceeds 123 UTF-8 bytes" }
}
internal fun WebSocketMessage.encoded(): ByteArray = when (this) {
    is WebSocketMessage.Text -> text.encodeToByteArray()
    is WebSocketMessage.Binary -> payload
}
