# ZIP

The archive API uses `io.Source`/`Sink` and explicit asynchronous ownership.
Metadata is bounded, file offsets are 64-bit, and entries stream in 64 KiB blocks.
Stored and Deflated entries are supported; encrypted and other compression
methods are reported explicitly rather than decoded incorrectly. ZIP64 headers
and forward-only writer data descriptors are supported.

```kotlin
ZipRuntime.open().use { runtime ->
    runtime.createArchive(destination).use { archive ->
        archive.addFile("documents/report.txt", source)
        archive.finish()
    }
    runtime.openArchive(input).use { archive ->
        archive.openEntry(0).use { entry ->
            entry.copyTo(output, maximumBytes = 32L * 1024 * 1024)
            check(entry.verified)
        }
    }
}
```

The native runtime owns one worker and serializes its operations. Source and sink
callbacks can suspend on their own I/O dispatchers and retain cancellation of the
current operation. They must not call back into the same ZIP runtime. Closing
waits for readers and resources before unloading Rust. Individual entry streams
must be closed; closing their archive also closes every remaining child. Set
`closeSource = false` / `closeSink = false` to borrow a resource explicitly.
The default transfers ownership, including on an opening failure.

`addFile` borrows its input until the call returns. `finish` is explicit and must
succeed before treating output as a valid archive. Closing an unfinished writer
does not append a directory or finalize it. The host decides whether to remove
the prefix or abort a surrounding storage transaction. No generic filesystem
rollback is implied by resource cleanup.

An entry becomes `verified` only after a successful EOF read checks CRC, declared
size and consumed compressed bytes. Dropping a partial stream never validates
it. `safeName` rejects traversal, absolute paths and nonportable special names;
filesystem extraction must additionally enforce its root and symlink policy.
This module does not automatically extract into the filesystem.

Entry streams can be copied into another archive on the same runtime. Foreign
callbacks and child jobs cannot re-enter an active runtime: such calls fail
explicitly instead of waiting for an owner lock that they already depend on.
Open archives/writers outside an active archive operation.

## Browser

The same `ZipRuntime.open()` selects the browser worker automatically. Resolve
the `zip` publication's `resources` classifier JAR and package its contents as
static assets under `nativekit/zip/`.
`runtime.openArchive(source)` accepts the same `RandomAccessSource` on every
platform. The browser worker suspends Rust parsing while the IO source reads
requested ranges asynchronously; a bounded read-ahead cache amortizes small
metadata reads. It does not spool the whole archive or require shared-memory
HTTP headers. Creating an archive accepts the same asynchronous `io.Sink`.
Platform factories and implementation classes are internal.

Each operation sends at most 64 KiB of input. The worker's output window is
bounded to 8 MiB and drained to the sink before the next operation. Browser
limits can lower the defaults. The worker permits at most 1024 live archive,
writer and entry handles. Its deadline terminates an unresponsive worker and
settles pending requests. Disposal closes resources before terminating it;
cancellation waits for a sent operation's reply before reusing its owner gate.
The original input is not modified or materialized as a whole-file buffer.

The Rust core and C ABI are in `native/`. The C header specifies callback
lifetime and layout. Build a standalone native library for ABI checks with
`cargo rustc --locked --manifest-path zip/native/Cargo.toml --release --lib --crate-type cdylib`.
Published native hosts use the combined `runtime` binary and its matching headers.
