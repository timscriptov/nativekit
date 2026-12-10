# Storage

`storage` adds a bounded transactional **key/value database**, typed settings,
metadata-backed offline blob caching, and OS-backed secret storage. It is not SQL.
All default factories select SDK-owned native or browser drivers.

```kotlin
val settings = Settings.open("com.example.app")
settings.edit { putString("theme", "dark"); putBoolean("notifications", true) }
val enabled = settings.boolean("notifications")
settings.closeAndJoin()

val db = KeyValueDatabase.open("com.example.app", "notes")
db.transaction { put("first", "hello".encodeToByteArray()); remove("obsolete") }
db.closeAndJoin()
```

Database transactions reload the latest revision under `flock`, `LockFileEx`, or
origin-wide Web Locks. The entire bounded private view publishes once after a
successful block. Two CRC32-validated generation snapshots recover the previous
commit if publication of a new OPFS handle was interrupted. CRC32 detects damage;
it is not authentication or encryption. If both nonempty generations are invalid,
opening fails. Limits must cover both retained generations; exceeding a configured
limit throws rather than rolling back to an older generation. An empty new OPFS
handle is not a committed snapshot. An error/cancellation after publication may
have committed: callers must read to resolve an uncertain outcome.

Transactions are limited to 64 pending operations, 10,000 keys, 1 MiB per value and
16 MiB per snapshot by default. Limits are explicit and capped. Values are copies;
transaction receivers expire when the block returns. Nested/cross-namespace
transactions and scoped leases throw typed reentry errors before acquiring a
second service mutex. Detached work must not escape a transaction. Closing cancels
and joins pending work and lease release; borrowed FileSystem services stay alive.

OfflineCache persists expiration, content type, ETag and LRU access data in the
same transactional metadata engine. A complete immutable blob is published before
its metadata. Unreferenced blobs are recovered before new writes under the cache namespace lease.
Expired entries remain available through allowStale until eviction or an explicit
prune(expiredBeforeMillis); default recovery does not erase stale offline content.
Entry count, blob bytes, total committed bytes, directory recovery work and pending
transactions are bounded (eight in-flight cache operations). Reads own their returned bytes; streaming inputs are
borrowed and materialized only up to the configured per-blob bound. Cache misses,
expiration and origin eviction never implicitly start network requests. Cache
contents can be discarded; it is not authoritative application data.

| Target | Secret backend |
| --- | --- |
| iOS / macOS | Apple Keychain (keyring explicit platform builder) |
| Windows | Current-user Windows Credential Manager |
| Linux | Desktop Secret Service over encrypted D-Bus secret session |
| Android Native | AndroidKeyStore AES-256-GCM key + authenticated app-private ciphertext |
| Browser | Explicit `Unsupported`; no portable OS-backed vault API |

Secret values are capped at 2048 bytes, operations at 32 pending, and native ABI
buffers/diagnostics have fixed bounds. Keys are never logged. Native values have a
versioned envelope; Android ciphertext authenticates the app ID and key as AAD.
The OS APIs may materialize an existing credential before the SDK checks its size.
Unavailable services, locked/access-denied vaults, missing keys, corrupt values and
limits are explicit; no plaintext or mock vault fallback exists. Some OS calls or
unlock dialogs are synchronous and cannot be forcibly dismissed by coroutine
cancellation; cancellation joins their completion before releasing the driver.

Apple Keychain uses the process application's normal keychain/accessibility policy;
no shared access group or biometric requirement is silently added. Host signing,
entitlements, simulator/device policy and locked-device behavior need actual OS
verification. Windows credentials have current-user scope, not isolation from
other programs running as that user. Linux needs a running session bus and Secret
Service implementation; headless installations may report Unavailable. Android
keys are OS-managed and are not claimed to be hardware-backed. Ciphertext is in
no-backup storage; restored/copied ciphertext without its key fails explicitly.

Root integration registers `:storage`, the six ABI1 exports in
`native/exports.txt`, and fresh native runtime resources. Android packages
`src/androidHost/java/com/mcal/storage/NativeKitSecrets.java` and calls the SDK-only
`AndroidSecretStorage.initialize(activity)` before application creation. It retains
one application-context helper and JavaVM per process, never an Activity.

Source tests include fixed-wire CRC fixtures, corruption/truncation, bounded
transactions, mount paths, native atomic writes/lease cancellation, and explicit
browser vault rejection. `storageRuntimeTests=true` adds real filesystem database,
recovery, overlapping-owner, settings and cache tests. The Rust OS-vault round-trip
is explicitly ignored until an operator requests it on an unlocked supported OS.
No compilation or tests were run in this source-only lane.

The separate Linux public API vault gate is opt-in and must run in a disposable,
unlocked Secret Service and private D-Bus session. It checks the expected backend,
the supplied runtime SHA-256, and the actual mapped library, then exercises binary
and empty values, missing entries, reopening, deletion and owner shutdown. It uses
a unique application ID and removes only its own fixture keys. It fails when the
vault or runtime is unavailable; it never falls back to a file or mock. Run it with
an absolute path to the freshly built runtime and its independently recorded hash:

```sh
./gradlew :storage:linuxX64Test \
  -PstorageSecretRuntimeTests=true \
  -PstorageSecretExpectedBackend=LinuxSecretService \
  -PstorageSecretRuntimePath=/absolute/fresh/libnativekit_runtime.so \
  -PstorageSecretRuntimeSha256=LOWERCASE_SHA256
```

The test overrides `LD_LIBRARY_PATH` for its process and rejects `LD_PRELOAD`.
It requires Linux `/proc/self/maps`; other OS vaults require their own host gate
and are not claimed as executed by this test. Shutdown waits for an active OS call,
but this test cannot force a synchronous vault operation to block or prove that an
OS dialog can be cancelled.
