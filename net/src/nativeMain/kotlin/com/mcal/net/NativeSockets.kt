package com.mcal.net

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

internal actual suspend fun openPlatformSockets(options: SocketRuntimeOptions): SocketRuntime {
    val client = openPlatformHttpClient(HttpClientOptions(systemProxy = false, maximumOpenResponses = options.maximumOpenSockets)) as NativeHttpClient
    try { client.abi.raw; return NativeSockets(client,options) }
    catch (error: Throwable) {
        withContext(NonCancellable) { try { client.closeAndJoin() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) } }
        throw error
    }
}
private class NativeSockets(private val client: NativeHttpClient, private val options: SocketRuntimeOptions) : SocketRuntime {
    override val capabilities = SocketCapabilities(true,true,true)
    private fun request(kind: String, address: SocketAddress, tcp: TcpOptions? = null, listener: TcpListenOptions? = null, udp: UdpOptions? = null): String = buildJsonObject {
        put("kind",kind); put("address",address.json()); put("openTimeoutMs",options.openTimeoutMillis)
        put("writeTimeoutMs",options.writeTimeoutMillis); put("maximumQueuedChunks",options.receiveQueueCapacity)
        put("noDelay",tcp?.noDelay ?: listener?.noDelay ?: true)
        put("backlog",listener?.backlog ?: 128); put("maximumPendingAccepts",listener?.maximumPendingAccepts ?: 8)
        put("maximumDatagramBytes",udp?.maximumDatagramBytes ?: 65507); put("broadcast",udp?.broadcast ?: false)
        put("reuseAddress",listener?.reuseAddress ?: udp?.reuseAddress ?: false); put("ipv6Only",listener?.ipv6Only ?: udp?.ipv6Only ?: true)
    }.toString()
    private suspend fun <T : NativeRawResource> open(request: String, create: (ULong, ResponseLease) -> T): T = runRequest(client.lifetime,client.scope) { lease ->
        var call: T? = null
        try {
            call = client.lifetime.create { create(client.abi.raw.open(client.id,request),lease) }
            call.awaitHead(); call
        } catch (error: Throwable) {
            withContext(NonCancellable) { try { call?.close() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) } }
            throw error
        }
    }
    override suspend fun connect(address: SocketAddress, options: TcpOptions): TcpConnection {
        requireDestination(address)
        return open(request("tcp",address,tcp=options)) { id,lease -> NativeTcp(client,id,this.options,lease) }
    }
    override suspend fun listen(address: SocketAddress, options: TcpListenOptions): TcpListener =
        open(request("listener",address,listener=options)) { id,lease -> NativeListener(client,id,this.options,lease) }
    override suspend fun bindUdp(address: SocketAddress, options: UdpOptions): UdpSocket =
        open(request("udp",address,udp=options)) { id,lease -> NativeUdp(client,id,this.options,lease) }
    override suspend fun closeAndJoin() { client.closeAndJoin() }
}

private abstract class NativeRawResource(
    protected val client: NativeHttpClient,
    protected val id: ULong,
    protected val options: SocketRuntimeOptions,
    private val lease: ResponseLease,
    private val kind: String,
) : com.mcal.io.IoResource {
    protected val abi get() = client.abi.raw
    protected val readLock = Mutex()
    protected val writeLock = Mutex()
    private val completion = atomic<CompletableDeferred<Unit>?>(null)
    private val metadata = atomic<NativeSocketHead?>(null)
    protected val head: NativeSocketHead get() = checkNotNull(metadata.value)
    protected fun ensureOpen() { if (completion.value != null) throw closed() }
    suspend fun awaitHead() {
        while (true) {
            val generation = client.pulse.value
            currentCoroutineContext().ensureActive(); ensureOpen()
            abi.head(id)?.let { check(it.kind == kind); metadata.value = it; return }
            client.pulse.changed(generation)
        }
    }
    protected suspend fun awaitSent() {
        while (true) {
            val generation = client.pulse.value
            currentCoroutineContext().ensureActive(); ensureOpen()
            if (abi.sent(id)) return
            client.pulse.changed(generation)
        }
    }
    protected suspend fun <T> io(timeoutMillis: Long?, block: suspend () -> T): T {
        try { return socketDeadline(timeoutMillis,block) }
        catch (error: Throwable) {
            if (error is CancellationException || error is NetworkException && error.kind == NetworkFailure.Timeout) {
                withContext(NonCancellable) { try { close() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) } }
            }
            throw error
        }
    }
    override suspend fun close() = withContext(NonCancellable) {
        val done = CompletableDeferred<Unit>()
        if (!completion.compareAndSet(null,done)) { checkNotNull(completion.value).await(); return@withContext }
        try {
            abi.cancel(id); client.pulse.signal()
            readLock.withLock { writeLock.withLock {
                while (true) {
                    val generation = client.pulse.value
                    if (abi.finished(id)) break
                    client.pulse.changed(generation)
                }
                check(abi.release(id)) { "Finished socket was not released" }
            } }
            done.complete(Unit)
        } catch (error: Throwable) { done.completeExceptionally(error) }
        finally { client.lifetime.retire(this@NativeRawResource); lease.release() }
        done.await()
    }
}
private class NativeTcp(client: NativeHttpClient,id: ULong,options: SocketRuntimeOptions,lease: ResponseLease) :
    NativeRawResource(client,id,options,lease,"tcp"), TcpConnection {
    override val localAddress: SocketAddress get() = head.local
    override val remoteAddress: SocketAddress get() = checkNotNull(head.peer)
    private var outputClosed = false
    override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int {
        byteRange(destination.size,offset,length)
        return io(options.readTimeoutMillis) { readLock.withLock {
            ensureOpen(); if (length == 0) return@withLock 0
            while (true) {
                val generation = client.pulse.value
                currentCoroutineContext().ensureActive(); ensureOpen()
                val wanted = minOf(length,64 * 1024)
                when (val n = abi.read(id,destination,offset,wanted)) {
                    -1L -> client.pulse.changed(generation)
                    0L -> return@withLock -1
                    else -> { check(n in 1..wanted.toLong()); return@withLock n.toInt() }
                }
            }
            @Suppress("UNREACHABLE_CODE") -1
        } }
    }
    override suspend fun write(source: ByteArray, offset: Int, length: Int) {
        byteRange(source.size,offset,length)
        io(options.writeTimeoutMillis) { writeLock.withLock {
            ensureOpen(); if (outputClosed) throw closed()
            var position = offset
            while (position < offset + length) {
                val count = minOf(offset + length - position,64 * 1024)
                while (true) {
                    val generation = client.pulse.value
                    currentCoroutineContext().ensureActive(); ensureOpen()
                    val n = abi.write(id,source,position,count)
                    if (n == count.toLong()) break
                    check(n == -1L); client.pulse.changed(generation)
                }
                awaitSent(); position += count
            }
        } }
    }
    override suspend fun flush() { writeLock.withLock { ensureOpen() } }
    override suspend fun shutdownOutput() = io(options.writeTimeoutMillis) { writeLock.withLock {
        ensureOpen(); if (outputClosed) return@withLock
        while (true) {
            val generation = client.pulse.value
            currentCoroutineContext().ensureActive(); ensureOpen()
            if (abi.shutdown(id)) break
            client.pulse.changed(generation)
        }
        awaitSent(); outputClosed = true
    } }
}
private class NativeListener(client: NativeHttpClient,id: ULong,options: SocketRuntimeOptions,lease: ResponseLease) :
    NativeRawResource(client,id,options,lease,"listener"), TcpListener {
    override val localAddress: SocketAddress get() = head.local
    override suspend fun accept(timeoutMillis: Long?): TcpConnection {
        socketTimeout(timeoutMillis)
        return socketDeadline(timeoutMillis) {
            runRequest(client.lifetime,client.scope) { lease ->
                var accepted: NativeTcp? = null
                try {
                    readLock.withLock {
                        while (true) {
                            val generation = client.pulse.value
                            currentCoroutineContext().ensureActive(); ensureOpen()
                            val call = client.lifetime.createOrNull {
                                abi.accept(id)?.let { NativeTcp(client,it,options,lease) }
                            }
                            if (call != null) { accepted = call; call.awaitHead(); return@withLock call }
                            client.pulse.changed(generation)
                        }
                        @Suppress("UNREACHABLE_CODE") error("unreachable")
                    }
                } catch (error: Throwable) {
                    withContext(NonCancellable) { try { accepted?.close() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) } }
                    throw error
                }
            }
        }
    }
}
private class NativeUdp(client: NativeHttpClient,id: ULong,options: SocketRuntimeOptions,lease: ResponseLease) :
    NativeRawResource(client,id,options,lease,"udp"), UdpSocket {
    override val localAddress: SocketAddress get() = head.local
    override suspend fun send(bytes: ByteArray, destination: SocketAddress) {
        requireDestination(destination)
        if (bytes.size > 65507) throw NetworkException(NetworkFailure.Limit,"Datagram exceeds its portable size limit")
        val snapshot = bytes.copyOf()
        io(options.writeTimeoutMillis) { writeLock.withLock {
            while (true) {
                val generation = client.pulse.value
                currentCoroutineContext().ensureActive(); ensureOpen()
                if (abi.sendDatagram(id,destination,snapshot)) break
                client.pulse.changed(generation)
            }
            awaitSent()
        } }
    }
    override suspend fun receive(): UdpDatagram = io(options.readTimeoutMillis) { readLock.withLock {
        while (true) {
            val generation = client.pulse.value
            currentCoroutineContext().ensureActive(); ensureOpen()
            val info = abi.datagramInfo(id)
            if (info != null) return@withLock UdpDatagram(abi.readDatagram(id,info.length),info.peer,info.originalLength,info.truncated)
            client.pulse.changed(generation)
        }
        @Suppress("UNREACHABLE_CODE") error("unreachable")
    } }
}
private class SocketResult<T>(val value: T)
private suspend fun <T> socketDeadline(timeoutMillis: Long?, block: suspend () -> T): T {
    if (timeoutMillis == null) return block()
    val result = withTimeoutOrNull(timeoutMillis) { SocketResult(block()) }
        ?: throw NetworkException(NetworkFailure.Timeout,"Socket operation deadline exceeded")
    return result.value
}
private fun byteRange(size: Int,offset: Int,length: Int) { require(offset >= 0 && length >= 0 && offset <= size && length <= size - offset) }
