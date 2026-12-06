# I/O

`Source` and `Sink` stream bytes with coroutine cancellation and explicit resource
ownership. `RandomAccessSource` and `RandomAccessSink` use 64-bit offsets so an
archive reader can fetch its directory without materializing the file. `source()`
and `sink()` add independent cursors; closing an adapter closes its owner unless
`closeUnderlying = false` is explicit.

```kotlin
NativeFiles.openRead(path).use { file ->
    file.source(closeUnderlying = false).use { input ->
        destination.sink(closeUnderlying = false).use { output ->
            input.copyTo(output, maximumBytes = 512L * 1024 * 1024)
        }
    }
}
```

The suspending `use` waits for closing even during cancellation and preserves an
operation failure when closing also fails. `IoResource` implements the shared
`runtime-core` asynchronous close protocol, so dependency scopes await file
disposal through `closeAndJoin()` as they do for ViewModels. Native stdio handles serialize seek,
read/write and close on I/O workers. POSIX descriptors are close-on-exec from
creation; Windows opens UTF-16 paths with inheritance disabled. Flush sends stdio
buffers to the OS; it does not promise a physical disk sync. File paths are host
paths, without a sandbox or directory traversal policy.

On Wasm, `BrowserFiles.openRead(blob)` reads only requested Blob ranges. The host
can pass a granted File System Access/OPFS handle to `openRead` or `openWrite`;
the library does not request permissions. A browser writer is transactional:
close commits it and flush commits and reopens it. An I/O call that fails or is
cancelled aborts its transaction. Normal closing, including `use` cleanup, commits
the bytes already written; `use` does not provide whole-operation rollback.
Calls after abort/close fail. Positions beyond JavaScript's exact
integer range are rejected. No whole-file buffer or TeleMesh bridge is involved.

`ByteArraySource` owns its input, and `ByteArraySink` requires a memory limit.
`readByteArray(maximumBytes)` is for bounded small payloads. Media and archives
should use streaming copy, whose byte limit rejects unexpectedly large sources.
