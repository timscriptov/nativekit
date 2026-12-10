# I/O

Application storage is available in `0.1.0-alpha.7`. A fresh Maven-only consumer
passed the same four conformance tests on Linux and Chrome using common code.

`FileSystem.applicationData("com.example.app")` opens application storage through
one API in `commonMain`. NativeKit selects the OS data directory or browser OPFS;
application code supplies neither native paths nor browser handles.

```kotlin
val files = FileSystem.applicationData("com.example.app")
files.createDirectories("notes")
files.openWrite("notes/hello.txt").use { output ->
    output.writeAt(0, "Hello".encodeToByteArray())
}
files.openRead("notes/hello.txt").use { input ->
    input.source(closeUnderlying = false).use { source ->
        val text = source.readByteArray(maximumBytes = 1024).decodeToString()
    }
}
files.openDirectory("notes").use { entries ->
    while (true) {
        val entry = entries.next() ?: break
        // Consume one name/type at a time; the directory is not materialized.
    }
}
```

The stable application ID creates a separate namespace:

| Target | Application data |
| --- | --- |
| Android | NDK-provided internal data directory, then `nativekit/<id>` |
| Linux | Absolute `XDG_DATA_HOME/<id>`, or `$HOME/.local/share/<id>` |
| Windows | `LOCALAPPDATA/<id>`, using UTF-16 Win32 APIs |
| Apple | `NSHomeDirectory()/Library/Application Support/<id>` |
| Browser | Origin-private `nativekit/<id>` directory |

The NativeKit Android host initializes storage before calling the application's
`create`. It copies the system directory and retains no Activity/JNI reference.
Using the I/O module from a custom Android host requires the SDK's opt-in
`AndroidStorage.initialize` integration point; ordinary NativeKit applications
do not call it.

Paths are relative, use `/`, and reject traversal, absolute paths and names
reserved by Windows. Empty paths denote the root for directory/info operations;
file opens and root deletion reject them. `info` returns null for missing paths
and reports native links/reparse entries without following the final component.
Opening paths and creating parent directories can follow native directory aliases.
This namespace is not a security sandbox against concurrent native filesystem
changes or other code in the process.

`openWrite` requires existing parents; `OpenExisting` never creates a missing
file. `delete` removes files, links and empty directories, returning false for
missing paths. Access/type/I/O errors throw `IoException`. Operations can make
partial progress before failure or cancellation; they do not provide rollback.
Each opened file or directory cursor is independently owned and must be closed.
`list(maximumEntries = ...)` offers bounded collection; `openDirectory` streams
entries in unspecified order and can observe concurrent changes.

Browser storage requires a [secure context and OPFS support](https://developer.mozilla.org/en-US/docs/Web/API/StorageManager/getDirectory).
It is subject to origin quotas, eviction and private-browsing restrictions.
An unavailable storage API throws `StorageUnavailableException`; OS/browser
failures are reported through the I/O error boundary. File writers retain
the transactional browser semantics described below.

The same four filesystem conformance scenarios run on Linux and real Chrome
OPFS. The I/O suite has 15 passing tests on each, including native directory
aliases and actual browser writer cancellation. All nine native variants and
the Android host compile; device execution on Android, Windows and Apple has
not been verified.

## Streams and host files

`Source` and `Sink` stream bytes with coroutine cancellation and explicit resource
ownership. `RandomAccessSource` and `RandomAccessSink` use 64-bit offsets so an
archive reader can fetch its directory without materializing the file. `source()`
and `sink()` add independent cursors; closing an adapter closes its owner unless
`closeUnderlying = false` is explicit.

`source(start, closeUnderlying, length)` optionally limits a cursor to a byte
region without copying it. Reads stop at the bound or earlier underlying EOF.
Each cursor keeps its own position; disposing a borrowed cursor leaves the file
open. Offset/length overflow is rejected before reading.

```kotlin
files.openRead("media/source.bin").use { file ->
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
buffers to the OS; it does not promise a physical disk sync. `NativeFiles`
remains available for explicit host paths, without a sandbox or directory
traversal policy. Application-private files use the common `FileSystem` API.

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


## Transactions and namespace views

`atomicWrite(path, bytes)` bounds materialization to 64 MiB. Native drivers sync
the owned temporary file, replace the destination atomically, and sync its parent
(Windows uses a write-through move after FlushFileBuffers). Cancellation before
publication preserves the prior committed bytes; an error after publication has
an uncertain outcome. Browser OPFS commits its transactional writer. A newly
created OPFS handle can remain empty after tab/process death, so durable protocols
must validate retained generations; `storage` implements that protocol.

`withExclusiveLease("namespace.lock") { ... }` scopes and joins an OS/origin-wide
lease. All participants must keep its lock path stable: never delete or replace it.
Acquisition polls native nonblocking locks with cancellation rather than blocking
an owner UI dispatcher. Nested/cross-namespace scoped acquisition is rejected with
IoReentryException. These names are a cooperative protocol, not a sandbox against
raw native or origin code which bypasses it.

`files.subtree("prefix")` borrows a service below a portable path;
`MountedFileSystem(mapOf("data" to files, "media" to media))` composes immutable
mounts with longest segment-boundary matching and synthetic parent directories.
Mount services stay borrowed; opened cursors/files retain independent ownership.
Native and browser system-driver path resolution follows those namespace views.
