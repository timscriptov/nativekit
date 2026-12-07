package com.mcal.net

import com.mcal.io.Sink
import com.mcal.io.Source
import com.mcal.io.IoResource
import com.mcal.runtime.AsyncCloseable

/** Host name or unbracketed IP literal. IPv6 interfaces use scopeId rather than a % suffix. */
public data class SocketAddress(public val host: String, public val port: Int, public val scopeId: UInt = 0u) {
    init {
        require(host.isNotEmpty() && host.length <= 1024 && host.encodeToByteArray().size <= 1024 &&
            host.none { it <= ' ' || it.code == 127 || it in "[]/@?#%\\" }) { "Invalid socket host" }
        require(port in 0..65535) { "Invalid socket port" }
        require(scopeId == 0u || ':' in host) { "IPv6 scope requires an IPv6 literal" }
    }
}
public data class SocketRuntimeOptions(
    public val maximumOpenSockets: Int = 32,
    public val openTimeoutMillis: Long = 15_000,
    public val readTimeoutMillis: Long? = null,
    public val writeTimeoutMillis: Long = 15_000,
    public val receiveQueueCapacity: Int = 4,
) {
    init {
        require(maximumOpenSockets in 1..256 && receiveQueueCapacity in 1..64)
        socketTimeout(openTimeoutMillis); socketTimeout(readTimeoutMillis); socketTimeout(writeTimeoutMillis)
    }
}
public data class TcpOptions(public val noDelay: Boolean = true)
public data class TcpListenOptions(
    public val backlog: Int = 128,
    public val maximumPendingAccepts: Int = 8,
    public val noDelay: Boolean = true,
    public val reuseAddress: Boolean = false,
    public val ipv6Only: Boolean = true,
) {
    init { require(backlog in 1..4096 && maximumPendingAccepts in 1..256) }
}
public data class UdpOptions(
    /** A smaller limit retains a prefix and reports originalSize/truncated explicitly. */
    public val maximumDatagramBytes: Int = 65_507,
    public val broadcast: Boolean = false,
    public val reuseAddress: Boolean = false,
    public val ipv6Only: Boolean = true,
) {
    init { require(maximumDatagramBytes in 1..65_507) }
}
public data class SocketCapabilities(public val tcp: Boolean, public val tcpListen: Boolean, public val udp: Boolean)

/** Full duplex. Closing this resource closes both directions; shutdownOutput sends FIN only. */
public interface TcpConnection : Source, Sink {
    public val localAddress: SocketAddress
    public val remoteAddress: SocketAddress
    public suspend fun shutdownOutput()
}
/** Accepted connections belong to SocketRuntime and survive closing their listener. */
public interface TcpListener : IoResource {
    public val localAddress: SocketAddress
    /** Timeout/cancellation does not close the listener or leave an accepted connection unowned. */
    public suspend fun accept(timeoutMillis: Long? = null): TcpConnection
}
public class UdpDatagram internal constructor(
    bytes: ByteArray,
    public val sender: SocketAddress,
    public val originalSize: Int,
    public val truncated: Boolean,
) {
    private val payload = bytes
    public val bytes: ByteArray get() = payload.copyOf()
}
public interface UdpSocket : IoResource {
    public val localAddress: SocketAddress
    /** Sends exactly one datagram, including empty ones. No delivery acknowledgement or retries. */
    public suspend fun send(bytes: ByteArray, destination: SocketAddress)
    public suspend fun receive(): UdpDatagram
}

/**
 * Owns ready and opening sockets. Closing cancels I/O, closes pending accepted peers and awaits
 * native worker cleanup. No proxy or TLS is added to raw TCP/UDP; use HTTP/WSS for those protocols.
 * Cancelling TCP reads/writes or UDP receives/sends closes that socket. Per-operation timeouts
 * report NetworkFailure.Timeout. A cancelled write can have sent a prefix.
 */
public interface SocketRuntime : AsyncCloseable {
    public val capabilities: SocketCapabilities
    public suspend fun connect(address: SocketAddress, options: TcpOptions = TcpOptions()): TcpConnection
    public suspend fun listen(address: SocketAddress, options: TcpListenOptions = TcpListenOptions()): TcpListener
    public suspend fun bindUdp(address: SocketAddress, options: UdpOptions = UdpOptions()): UdpSocket
    public companion object {
        public suspend fun open(options: SocketRuntimeOptions = SocketRuntimeOptions()): SocketRuntime = openPlatformSockets(options)
    }
}
internal expect suspend fun openPlatformSockets(options: SocketRuntimeOptions): SocketRuntime
internal fun socketTimeout(value: Long?) { require(value == null || value in 1..86_400_000) { "Socket timeout must be 1 ms to 24 h, or null" } }
internal fun requireDestination(address: SocketAddress) { require(address.port != 0) { "Destination port must be nonzero" } }
