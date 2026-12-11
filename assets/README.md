# Assets

`AssetLoader.open` uses NativeKit application storage and HTTP on each supported host. Supply an
account-specific namespace and change it when the account changes. Network caching and sharing
are disabled unless the request supplies a credential partition; rotate it whenever credentials
or ambient browser cookies change. All request headers participate in the cache identity. File
cache identities require an application-supplied revision. Byte snapshots are copied on input
and output.

`CacheFirst` and `OfflineOnly` deliberately return stored bytes without freshness validation;
use `Refresh` when freshness matters. Responses marked `no-store` or `Vary: *` are not stored.
The budgets cover cache entries, while caller snapshots and up to `concurrentLoads` bounded input
buffers are additional. Disk records have a SHA-256 integrity check and invalid partial writes
are discarded. Cache storage is disposable and does not provide a multi-process transaction or
an access-control boundary. Do not use the same namespace from multiple processes at once.

Cancel the owning scope or call `closeAndJoin` before destroying the host. A close waits for all
loads and HTTP transport cleanup. Device and browser execution still require platform validation.
