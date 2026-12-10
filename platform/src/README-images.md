# Window image ownership and identity

For Linux host tests against the current source, build the combined runtime for
Linux first and compute the resulting library's SHA-256:

```sh
./gradlew :runtime:buildLinuxX64Runtime
sha256sum runtime/build/native-source/linuxX64/libnativekit_runtime.so
```

Then explicitly select that exact fresh file and hash:

```sh
./gradlew :platform:linuxX64Test -PlinuxHostTests=true \
  -PlinuxHostTestRuntime=/absolute/path/to/libnativekit_runtime.so \
  -PlinuxHostTestRuntimeSha256=LOWERCASE_SHA256
```

The two properties are required together. The test asset task verifies the source
and staged library hashes and tracks both as inputs; an invalid override fails
instead of selecting a pinned runtime. Without an override, the existing pinned
host-test asset path remains available. This choice does not change application
runtime selection or demonstrate execution on other platforms.

The SDK's Android, UIKit, browser, SDL (Linux/Windows/macOS), and GTK hosts open
ImageUiOwner before ApplicationWindow attaches its composition owner. The window
scope contains the actual ImageUiOwner context element, and its normal canvas
resolver delegates to that owner before custom/capture sources. Application code
uses the common AsyncImage widget; it provides no OS image adapter or second cache.

Every launch needs ApplicationIdentity(applicationId, assetNamespace). Generated
launchers wrap their app with `.withIdentity(ApplicationIdentity(gradleId,"public"))`.
A common app may override NativeKitApplication.identity with a same-app, opaque
account namespace; the SDK preserves it and rejects a generated-ID mismatch.
Manual host starts must supply identity explicitly. There is no global cross-app
fallback. NativeKitApplication implementations remain source compatible through
the nullable default, but an unidentified manual launch fails before SDK OS/device
startup. Namespace is bounded, non-secret and redacted in toString. Recreate the
window/owner when account scope changes. Authenticated network caching still needs
an explicit AssetSource.Network partition; public launch identity never adds one.

Desktop/GTK startup pumps their native loops while the common factory suspends.
Android/UIKit initialize images in UI coroutines; lifecycle events that arrive
during startup are preserved instead of being reset to Created. Closing cancels
startup and joins a late owner before fonts/dispatcher teardown.

WindowImageResources is an internal ownership coordinator, not another cache.
It uses the same UI dispatcher and a private staging job/lifecycle so onDestroy
can immediately cancel application/device/JNI work. Stop/terminal host lifecycle
clears presentation and cancels image requests; backend teardown is deferred until
the scene and its effects have joined. The image owner, its pool/loader, and all
staging work close before text/native runtime handles and the UI dispatcher.
NativeSurface retains the canonical runtime.AsyncCloseable protocol.

Android startup initializes AndroidSecretStorage next to AndroidStorage. Root
packaging includes the storage-owned Java helper/R8 resources; no app JNI hook is
needed. Root also adds platform's image-ui/storage dependencies and registers the
shared identity wrappers in generated launchers.

Linux SDL/GTK, Windows, and macOS use the computed native runtime path for text/capture
and the scoped image binding. A manual explicit runtimePath therefore selects the
same image library for that window, without changing another window or process
environment. macOS defaults bind the bundled Root dylib as well. iOS retains
its environment/process-root lookup for force-loaded static Root; any explicit
desktop runtimePath selects exactly that library with no fallback.
The internal image-context supplement cannot replace the UI dispatcher or owner
Job. Its binding reaches both the staging owner and window coroutine context.
Native tests can retain NATIVEKIT_RUNTIME_LIBRARY for unbound standalone decodes;
normal common AsyncImage code supplies no native path or platform adapter.

Common source tests cover explicit identity, context/resolve delegation, delayed
startup cancellation, and a scene-finalizer teardown barrier. Browser/native host
gates assert the automatically installed context; the real browser image gate
checks Canvas2D pixels and image-worker disposal through the SDK widget. No builds,
compilers, tests or device/browser execution ran in this source-only lane.
