# Network

HTTP/HTTPS and WebSocket use one `commonMain` API. `HttpClient.open()` selects the SDK's
native Rust transport or browser implementation. Application code supplies
no transport adapter.

```kotlin
val client = HttpClient.open()
try {
    client.execute(HttpRequest("https://example.com/data")).use { response ->
        // HTTP error statuses also have a readable body.
        val bytes = response.body.readByteArray(maximumBytes = 1024 * 1024)
    }
    val files = FileSystem.applicationData("com.example.app")
    client.execute(HttpRequest(
        "https://example.com/upload",
        method = "POST",
        body = HttpBody.file(files, "photo.jpg"),
    )).use { response ->
        response.body.copyTo(destination, maximumBytes = 1024 * 1024)
    }
} finally {
    client.closeAndJoin()
}
```

Import the streaming helpers from `com.mcal.io`. `destination` is an owned
`Sink`. Large downloads should use `copyTo`; `readByteArray` requires an explicit
memory limit. Requests validate URLs and headers before network I/O. URL
credentials and caller-controlled body framing are rejected.

HTTP field names are ASCII tokens. Header values in the original `HttpHeaders`
constructor and getters are byte strings: each character U+0000..U+00FF maps to
one wire byte, without implicit UTF-8 conversion. This preserves existing binary
field values. For protocols that specify UTF-8, use
`HttpHeaders().plusUtf8("X-Name", "café-你好")` and `headers.getUtf8("X-Name")`;
the latter throws `HttpHeaderEncodingException` for malformed UTF-8. Use
`headerValueFromBytes` and `headerValueBytes` for exact byte access. These helpers
reject invalid field bytes and injection attempts; UTF-8 text helpers also reject
Unicode controls. They apply the
header size limit to encoded bytes. Do not pass an already encoded byte string to
`plusUtf8`: it expects Unicode text. `rfc8187FilenameParameter` creates an ASCII
`filename*=UTF-8''...` parameter for use in `Content-Disposition`.

The browser uses Fetch's byte-string header rules. CORS still determines which
request fields may be sent and which response fields are visible; browsers also
combine some repeated response fields and do not support custom WebSocket headers.

The opt-in wire tests use the real local HTTP fixture in
`src/testFixtures/http_server.py`; its `/header-echo` endpoint returns the raw
request field bytes in the body and echoes them in a response field. The fixture
must be started and managed by the test operator, who supplies its HTTP URL in
`NATIVEKIT_NET_TEST_URL`. With a freshly built combined Linux runtime and its
independently recorded SHA-256, run:

```sh
NATIVEKIT_NET_TEST_URL="$FIXTURE_HTTP_URL" ./gradlew :net:linuxX64Test \
  -PnetNativeTests=true -PnetTestRuntime=/absolute/fresh/libnativekit_runtime.so \
  -PnetTestRuntimeSha256=LOWERCASE_SHA256 \
  --tests '*NativeHttpClientTest.nonAsciiByteStringHeaderRoundTripsAsExactBytes*'
```

The gate verifies the runtime hash before execution, preloads it, and checks its
actual Linux mappings while rejecting a competing standalone Net library. The
browser counterpart requires installed Chrome and the same running fixture:

```sh
CHROME_BIN=/absolute/path/to/chrome NATIVEKIT_NET_TEST_URL="$FIXTURE_HTTP_URL" \
  ./gradlew :net:wasmJsBrowserTest -PnetBrowserTests=true --rerun-tasks \
  --tests '*BrowserHttpClientTest.nonAsciiByteStringHeaderRoundTripsAsExactBytes*'
```

The browser HTTP driver is compiled from `BrowserFetch.kt` and
`BrowserHttpClient.kt` into the test Wasm; it has no separately staged Net
resources JAR. `--rerun-tasks` rebuilds the test driver instead of using an old
published artifact. These tests cover exact UTF-8 bytes, legacy single-byte
values and malformed UTF-8; the fixture must permit and expose the test headers
through CORS. A successful test on one host does not establish other OS behavior.

Responses and WebSocket connections share the `maximumOpenResponses` budget.
Each response owns its body and a slot. Close it even
after EOF. Completed, closed responses retire from the client rather than
accumulating for the client's entire lifetime. Closing a client cancels pending
requests and body reads, awaits their cleanup and joins the native worker.
Closing is idempotent; an earlier cleanup failure remains observable.

On Unix the SDK blocks `SIGPIPE` on its own network worker and inherited helper
threads, so a peer closing during a write produces a network error rather than
terminating a foreign host. The application's process signal handlers and caller
thread mask are preserved. No application signal setup is required.

`HttpBody.bytes` owns a copy. `HttpBody.stream` opens a fresh `Source` for each
execution, and the client closes it. A known length must match the source's
actual length. File uploads use the shared `FileSystem` API: bounded native
chunks or an immutable browser Blob snapshot, without copying an entire browser
file into Wasm memory. Other browser sources are buffered up to
`maximumBufferedUploadBytes` (32 MiB by default). Reading cancellation may close
the response; callers should always dispose it before retrying.

`HttpBody.range(file, offset, length)` sends a bounded region of an already open
`RandomAccessSource`. It borrows the file, creates an independent cursor per
execution and never closes the borrowed owner. Keep its contents stable until
the requests finish. The browser sends the corresponding Blob slice, bypassing
the Wasm buffer budget just like full-file uploads.

Set `HttpRequest.redirectPolicy = HttpRedirectPolicy.Reject` when a request must
not be forwarded. Both drivers reject 301/302/303/307/308 before contacting the
target; 304 remains an ordinary response. The default retains automatic redirect
handling and the native client's configured limit.

Connection, response-header, body-read and whole-call deadlines are separate.
Header and whole-call deadlines default to disabled; the body-read deadline is
60 seconds. Header waiting includes network upload. The whole-call deadline
also runs while a response consumer is idle. Requests do not add hidden retries.

The native driver verifies TLS roots and hostnames, supports additional PEM
roots, system/custom proxies, redirect limits, decoded or raw response bodies,
and bounded streaming uploads. HTTPS redirects to plain HTTP are rejected.
There is no option to disable certificate validation.

Browser capabilities reflect browser policy. Fetch controls TLS, proxies,
redirect limits and content decoding; unsupported overrides throw
`NetworkFailure.Unsupported`. Fetch also applies CORS, mixed-content and cookie
policies, and combines repeated response headers. Browser-controlled request
headers are rejected rather than silently dropped. Browser failure reporting
cannot expose all underlying TLS or connection details. Cookies use Fetch's
`same-origin` policy. This driver does not add a credential store or cookie jar.

`HttpCapabilities.streamingUpload` describes arbitrary `Source` streaming;
browser Blob/file uploads do not require that capability. Unsupported browser
options should be selected using capabilities rather than platform branches.

This module is under development and is not included in the published SDK yet.
The shared Rust runtime contains its network ABI; the common client has been
tested against that binary on Linux and against Fetch in Chrome. The Android
launcher declares internet access. All nine Native KLIB variants compile;
execution on other OSes and updated host archives remain unfinished.

## TCP and UDP

`SocketRuntime.open()` selects the SDK's driver. TCP connections implement the
same `com.mcal.io.Source` and `Sink` interfaces as files and HTTP bodies. Listeners
and UDP sockets use the same common API on every target; application platform
adapters are unnecessary.

```kotlin
val sockets = SocketRuntime.open()
try {
    sockets.connect(SocketAddress("example.com", 1234)).use { connection ->
        connection.write("request".encodeToByteArray())
        connection.shutdownOutput()
        val reply = connection.readByteArray(maximumBytes = 1024 * 1024)
    }
    sockets.bindUdp(SocketAddress("0.0.0.0", 0)).use { socket ->
        socket.send(byteArrayOf(1, 2, 3), SocketAddress("127.0.0.1", 9000))
        val datagram = socket.receive()
        if (datagram.truncated) handleOversizedPacket(datagram.originalSize)
        else consumeBytes(datagram.bytes)
    }
} finally {
    sockets.closeAndJoin()
}
```

TCP reads and writes progress independently, with bounded receive queues and
serialized operations in each direction. `write` awaits the OS write, not receipt
by the peer. `shutdownOutput` sends FIN while preserving incoming data; closing
the connection closes both directions. Host names and unbracketed IPv4/IPv6
literals are supported; IPv6 interfaces use `SocketAddress.scopeId`.

`listen(SocketAddress("127.0.0.1", 0))` asks the OS for a free port, exposed by
`listener.localAddress`. `accept(timeoutMillis)` preserves the listener on timeout
or cancellation. Accepted connections belong to the runtime and survive listener
closing. Capacity failures preserve queued peers. Listener options control the OS
backlog, pending accepted queue, address reuse, IPv6-only mode and TCP no-delay.

UDP preserves packet boundaries, including empty packets. Portable sends are
limited to 65,507 bytes. The SDK receives an entire ordinary IP datagram before
applying `maximumDatagramBytes`, so a retained prefix reports its original length
and `truncated` flag consistently. `UdpDatagram.bytes` returns a copy. Broadcast,
address reuse and IPv6-only mode are explicit options; IPv6 dual-stack sends map
IPv4 destinations when enabled. Sending does not acknowledge delivery or retry.

`SocketRuntimeOptions` sets the shared resource budget, queue capacity, opening,
read and write deadlines. Opening includes DNS and queue waiting. Read defaults
to unlimited; operation timeouts accept 1 ms through 24 h. A write failure may
have sent a prefix. Cancelling TCP/UDP I/O closes that socket to prevent abandoned
operations; closing the runtime cancels all I/O and joins its worker. Native DNS
uses the OS resolver, whose blocking cleanup can delay the final worker join.
Raw sockets do not implicitly add TLS or proxies; HTTPS and WSS provide the
corresponding higher-level transports.

Ordinary browser clients expose `SocketCapabilities(false, false, false)`.
The factory still works; unsupported TCP/listener/UDP operations report
`NetworkFailure.Unsupported`. Use HTTP/WebSocket when their browser capabilities
fit the protocol. No WebSocket tunnel is silently substituted for raw TCP/UDP.

## WebSocket

```kotlin
client.webSocket(WebSocketRequest(
    "wss://example.com/events",
    protocols = listOf("chat"),
)).use { socket ->
    socket.send(WebSocketMessage.Text("hello"))
    when (val message = socket.receive()) {
        is WebSocketMessage.Text -> showText(message.text)
        is WebSocketMessage.Binary -> consumeBytes(message.bytes)
        null -> handlePeerClosed(socket.closeInfo)
    }
}
```

Messages keep frame boundaries, including empty text and binary messages.
Binary messages own a copy of their input. One sender and one receiver can run
concurrently; calls within each direction are serialized. `send` awaits transport
flush, not acknowledgement by the recipient. Queued messages are delivered before
a terminal error. A clean peer close returns `null`. Close the resource after
either result. Cancellation of a send or receive aborts the connection, avoiding
an abandoned operation consuming a later message. There is no implicit reconnect
or replay; applications decide whether replay is safe.

`WebSocketOptions` sets separate open, write and close deadlines, a maximum message
size, and an incoming queue limit. The default queue holds four messages of at most
1 MiB each; the total configured queue budget cannot exceed 64 MiB. The native
transport pauses input when the queue is full. The
[browser WebSocket API cannot pause incoming messages](https://developer.mozilla.org/en-US/docs/Web/API/WebSocket),
so its driver closes with `NetworkFailure.Limit` on overflow rather than growing
the SDK queue. The browser may allocate incoming frames before the SDK validates
their size. Native replies to protocol pings independently of application reads,
subject to incoming backpressure.

Custom request headers, handshake response headers and upgrade rejection status
are exposed through `webSocketCapabilities`. Browsers hide all three and reject
custom request headers with `NetworkFailure.Unsupported`. TLS roots, hostname
verification and proxies use the same client configuration as HTTP. Native does
not follow WebSocket upgrade redirects. Browsers apply their own network policy.
An exposed rejection status is available as `NetworkException.httpStatus`.

Observe `socket.state` for connection state and `closeInfo` for the final peer
code/reason. Portable caller-supplied close codes are `1000` or `3000..4999`, with
a [reason of at most 123 UTF-8 bytes](https://developer.mozilla.org/en-US/docs/Web/API/WebSocket/close).
Closing awaits the configured handshake deadline and releases SDK operations,
timers, callbacks and client capacity. Parent closing aborts children immediately
and joins the native worker. Browser cleanup detaches SDK handlers and initiates
browser closing; the browser owns the actual TCP/TLS connection lifetime.

## Resumable downloads

```kotlin
val downloads = HttpDownloads(client, files)
val result = downloads.download(
    "https://example.com/photo.jpg",
    "inbox/photo.jpg",
    options = HttpDownloadOptions(maximumBytes = 512L * 1024 * 1024),
    progress = { updateProgress(it.downloadedBytes, it.totalBytes) },
)
// Read result.path after completion. An interrupted target contains a partial file.
```

Calling `download` again, including with a new client/downloader instance, reads
the persisted prefix and checkpoint. The helper uses
[Range/If-Range with a strong ETag](https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.5)
to validate the remaining bytes. It checks range offsets, lengths and the final
resource URL before appending. A changed representation, changed redirect target,
ignored range or missing strong validator causes a fresh transfer. A matching
416 response can confirm an already complete file. Segmented responses continue
within a configurable request budget.

The helper streams directly to application storage. Cancellation or a network
failure closes the writer and preserves its prefix. HTTP status failures and
invalid ranges preserve an existing prefix. Byte limits apply before writing
past the limit. No implicit retry loop hides failures: the caller decides when
to retry, and that next call performs validation and resume.

The SDK owns Range, If-Range, representation negotiation and its bounded
checkpoint files under `.nativekit-http-downloads`. Browser Fetch requests
[identity encoding for ranges](https://fetch.spec.whatwg.org/#http-network-or-cache-fetch).
Cross-origin servers must permit If-Range and expose ETag/Content-Range to the
browser. Applications use the same API on both drivers.

Existing nonempty files without a matching checkpoint are not adopted. `reset(path)`
explicitly deletes a target and its checkpoint, including corrupt state. One
downloader rejects concurrent use of the same target; separate instances or
processes must coordinate exclusive ownership. Normal writer closing persists
the prefix; this API does not add filesystem power-loss guarantees.

## Resumable uploads

```kotlin
val uploads = TusUploads(client, files)
val result = uploads.upload(
    "https://example.com/uploads/",
    "outbox/video.mp4",
    progress = { updateProgress(it.uploadedBytes, it.totalBytes) },
)
// result.url identifies the completed remote upload.
```

The endpoint must support [tus 1.0 core and creation](https://tus.io/protocols/resumable-upload).
An ordinary POST service cannot resume a partial upload without a corresponding
server protocol. The helper discovers tus support, creates a resource, persists
its URL and streams bounded PATCH regions. A retry, including with a new client,
reads the server's authoritative HEAD offset. That offset can be inside an
unacknowledged chunk. A 409 triggers HEAD resynchronization within the request
budget; an expired 404/410 starts a new resource. Progress counts confirmed bytes.
No connection failure is retried implicitly and no remote resource is implicitly
deleted. Optional checksum, concatenation and termination extensions are not used.

The source is opened once and remains unchanged by the SDK. Keep it immutable
while a call is active. Each call computes SHA-256 incrementally with
[KotlinCrypto SHA-2 0.8.0](https://github.com/KotlinCrypto/hash) (Apache-2.0),
using a 64 KiB buffer. A different length or digest on a later call creates a new
upload; it cannot append a different file to a previous prefix. This fingerprint
identifies source contents; TLS and server authorization provide transport and
access security. HEAD must expose the original SDK fingerprint metadata.

Creation Location references can be relative; they must remain on the same
HTTP(S) origin. URL credentials, fragments and ambiguous authorities are rejected;
international hostnames must use ASCII/Punycode. All upload requests reject HTTP
redirects, preventing forwarding of a file or authorization headers. Browser
servers must permit OPTIONS/HEAD/POST/PATCH and tus request headers through CORS,
and expose Location, Tus-Version, Tus-Extension, Tus-Max-Size, Tus-Resumable,
Upload-Offset, Upload-Length and Upload-Metadata. Authentication uses the supplied
headers or same-origin Fetch cookies.

Private checkpoints under `.nativekit-http-uploads` contain the resource URL,
source path, length and digest. They never store authentication headers. Use
application-private storage because an upload URL may itself be a capability.
Corrupt checkpoints require explicit `reset(creationUrl, path)`. Reset removes
only local resume state, preserving the original file and remote resource.
One helper rejects concurrent use of the same endpoint/path; separate helpers
or processes must coordinate. Normal closing persists metadata without adding
filesystem power-loss guarantees. Browser storage remains subject to eviction.
