# Network

HTTP/HTTPS uses one `commonMain` API. `HttpClient.open()` selects the SDK's
native Rust transport or browser Fetch implementation. Application code supplies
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

Each response owns its body and a slot in `maximumOpenResponses`. Close it even
after EOF. Completed, closed responses retire from the client rather than
accumulating for the client's entire lifetime. Closing a client cancels pending
requests and body reads, awaits their cleanup and joins the native worker.
Closing is idempotent; an earlier cleanup failure remains observable.

`HttpBody.bytes` owns a copy. `HttpBody.stream` opens a fresh `Source` for each
execution, and the client closes it. A known length must match the source's
actual length. File uploads use the shared `FileSystem` API: bounded native
chunks or an immutable browser Blob snapshot, without copying an entire browser
file into Wasm memory. Other browser sources are buffered up to
`maximumBufferedUploadBytes` (32 MiB by default). Reading cancellation may close
the response; callers should always dispose it before retrying.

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
execution on other OSes, updated host archives, WebSocket, TCP/UDP and resumable
uploads remain unfinished.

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
