# NativeKit

Application libraries for Kotlin/Native and Kotlin/Wasm.

| Module | Purpose |
| --- | --- |
| `ui` | Declarative UI, layout, lazy lists, text input, focus, themes and widgets |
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

`SavedStateHandle` stores small serializable UI values. `SavedStateRegistry`
combines providers into a snapshot and retains restored entries until they
are consumed. The application supplies persistence and encryption, with
separate namespaces for accounts and windows. Message history, file contents,
credentials and live native handles belong in their respective repositories.

Applications install their UTF-8 catalogs through `StringResources.install`
or configure a resource directory before creating localized widgets.
Emoji image assets are under `emoji/src/resources/emoji`; the host provides
image decoding and rendering.

## License

MIT. The Fluent Emoji artwork retains its upstream MIT license in
`emoji/src/resources/emoji/LICENSE-Fluent-Emoji.txt`.
Source provenance is recorded in the corresponding modules.
