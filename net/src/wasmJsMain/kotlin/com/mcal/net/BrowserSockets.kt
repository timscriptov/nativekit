package com.mcal.net

import kotlinx.atomicfu.atomic

internal actual suspend fun openPlatformSockets(options: SocketRuntimeOptions): SocketRuntime = BrowserSockets()
private class BrowserSockets : SocketRuntime {
    override val capabilities = SocketCapabilities(false, false, false)
    private val disposed = atomic(false)
    private fun unavailable(): Nothing {
        if (disposed.value) throw closed()
        throw NetworkException(NetworkFailure.Unsupported, "Browsers do not expose raw TCP listeners, TCP connections or UDP sockets; use HTTP or WebSocket")
    }
    override suspend fun connect(address: SocketAddress, options: TcpOptions): TcpConnection { requireDestination(address); unavailable() }
    override suspend fun listen(address: SocketAddress, options: TcpListenOptions): TcpListener = unavailable()
    override suspend fun bindUdp(address: SocketAddress, options: UdpOptions): UdpSocket = unavailable()
    override suspend fun closeAndJoin() { disposed.value = true }
}
