# NativeKit

Application libraries for Kotlin/Native and Kotlin/Wasm.

| Module | Purpose |
| --- | --- |
| `ui` | Declarative UI, layout, lazy lists, text input, focus, themes and widgets |
| `rhi` | Graphics contracts and a typed Kotlin/Native boundary to Rust/wgpu |
| `di` | Singleton, factory and scoped dependency ownership |
| `navigation` | Typed routes, entry identities, results and back-stack snapshots |
| `viewmodel` | Structured coroutine ownership and resource cleanup |
| `lifecycle` | Visibility-aware structured work for windows and screens |
| `savedstate` | Typed observable UI state and snapshot providers |
| `emoji` | Emoji lookup, Unicode handling and Fluent Emoji assets |
| `markdown` | Message formatting and fenced code parsing |
| `localization` | UTF-8 catalogs and account-local language selection |
| `browser` | Kotlin/Wasm host boundary |

The modules use their own runtime and do not depend on Jetpack Compose or Koin.
Packages remain under `com.mcal`.

The repository is being extracted from TeleMesh. JitPack publishes the Kotlin
libraries for all declared targets. Native renderer packaging and application
integration are still in progress before the first stable release.

## Build

Use JDK 17 or newer. The Gradle wrapper selects the matching Kotlin compiler.

```sh
./gradlew linuxX64Test --no-daemon --max-workers=1
./gradlew publishToMavenLocal -PreleaseVersion=0.1.0-SNAPSHOT
```

The default target is `linuxX64`. Select targets with
`-PdevTarget=linuxX64,androidNativeArm64,wasmJs`, or `-PdevTarget=all`.
Final Apple binaries require Xcode on macOS.

## Lifecycle and saved state

Each window or navigation entry owns a lifecycle. Hosts move it between
`Created`, `Started`, `Resumed` and terminal `Destroyed` states.
`repeatOn` cancels inactive work and waits for cleanup before restarting it.
`NavigationHost` assigns each stack entry its own lifecycle, dependency scope,
ViewModel store and saved-state registry. Its host ID distinguishes windows.
On removal it waits for entry models to stop before releasing dependencies.

`SavedStateHandle` stores small serializable UI values. `SavedStateRegistry`
combines providers into a snapshot and retains restored entries until they
are consumed. The application supplies persistence and encryption, with
separate namespaces for accounts and windows. Message history, file contents,
credentials and live native handles belong in their respective repositories.

Applications install their UTF-8 catalogs through `StringResources.install`
or configure a resource directory before creating localized widgets.
Emoji image assets are under `emoji/src/resources/emoji`; the host provides
image decoding and rendering. The `emoji` publication includes a `resources`
classifier JAR containing the artwork and its license.

## Dependency ownership

Use qualifiers such as `named("server")` when a type has multiple definitions.
Factories receive `Parameters`; their results belong to the caller. A scoped
definition can name its owner kind, for example `scoped(kind = "account")`.
Screen scopes then share the appropriate account service while owning their
own screen models. Closing a parent closes descendants before its services.
Configure and resolve the graph on its owner dispatcher.

Use `closeAndJoin` for scopes that own ViewModels or other `SuspendCloseable`
resources. It waits for child owners before closing their dependencies and
continues cleanup after cancellation or a failed destructor. Concurrent callers
wait for the same teardown. Synchronous `close` rejects such a scope before
releasing anything, so dependent work cannot outlive an already closed service.

## Renderer

`renderer` contains the Rust/wgpu frame graph and shared WGSL pipelines for
rounded shapes, image textures, glyph masks and a blurred glass backdrop.
It renders into an offscreen texture and presents through the same pipeline
on native surfaces. Presentation preserves encoded RGB on unorm and sRGB
swap chains.

The native C interface is declared in `renderer/include/nativekit_renderer.h`.
Contexts belong to their creating thread; IDs are never reused. Frame commands
are batched, uploads are copied before returning, and errors stay inside the ABI.
`NK_RETRY` requests a later frame; `NK_SUSPENDED` skips drawing until the surface
resumes. Detach before destroying a native window, keep its display connection
alive until context destruction, and explicitly attach a replacement window.
Resizing a detached context cannot revive its destroyed surface.

Build with the pinned Rust toolchain:

```sh
cargo build --locked --manifest-path renderer/Cargo.toml
cargo test --locked --manifest-path renderer/Cargo.toml --features gpu-tests -- --test-threads=1
```

The GPU tests require a Vulkan software adapter; the Linux surface test also
requires an X11 session and the X11 development library. The typed
`NativeWgpuContext` loads that ABI without a JVM or C++ bridge. Native hosts
provide a surface descriptor and keep window ownership separate from rendering.
Packaged native renderer binaries are still required for application use.

After building the Rust library, verify the Kotlin/Native boundary on Linux:

```sh
NATIVEKIT_WGPU_LIBRARY="$PWD/renderer/target/debug/libnativekit_renderer.so" \
  ./gradlew :rhi:linuxX64Test -PwgpuTests=true
```

## License

MIT. The Fluent Emoji artwork retains its upstream MIT license in
`emoji/src/resources/emoji/LICENSE-Fluent-Emoji.txt`.
Source provenance is recorded in the corresponding modules.
