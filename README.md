# NativeKit

Application libraries for Kotlin/Native and Kotlin/Wasm.

| Module | Purpose |
| --- | --- |
| `ui` | Declarative UI, layout, lazy lists, text input, focus, themes and widgets |
| `ui-renderer` | Shared UI canvas backed by the graphics device |
| `platform` | Application window API with Android, Linux and browser hosts |
| `gradle-plugin` | Android, Linux and browser launcher generation and runtime packaging |
| `rhi` | Graphics device, glyph atlas and a typed Kotlin/Native boundary to Rust/wgpu |
| `text` | Font registration, shaping, rasterization, UTF-16 carets and selection |
| `image-editor` | Immutable photo transforms, adjustments, drawing, layers and shaped text |
| `input` | Keyboards, pointers, precise scrolling and controller navigation |
| `capture` | Android/browser camera, JPEG, voice/video recording, lifecycle binding and bounded analysis |
| `io` | Application storage, streaming directories, asynchronous byte streams and random-access files |
| `net` | HTTP/HTTPS through shared Native/Fetch factories; source-only, runtime packaging in progress |
| `audio` | Shared PCM streams, mixer, conversion/effects and Native/WebAudio drivers with window-owned lifetimes; see module limitations |
| `media` | Window-owned streaming audio decoders/player, seeking and bounded Native/Wasm IO; source-only, shared runtime packaging in progress |
| `zip` | Streaming ZIP/ZIP64 archives through one Native/Wasm API and asynchronous IO |
| `runtime-core` | Awaited asynchronous resource disposal and explicit resource owners |
| `qr` | Text/binary QR encoding and recognition with a shared Rust engine on Native/Wasm |
| `di` | Singleton, factory and scoped dependency ownership |
| `navigation` | Typed routes, entry identities, results and back-stack snapshots |
| `viewmodel` | Structured coroutine ownership and resource cleanup |
| `lifecycle` | Visibility-aware structured work for windows and screens |
| `savedstate` | Typed observable UI state and snapshot providers |
| `emoji` | Emoji lookup, Unicode handling and Fluent Emoji assets |
| `markdown` | Message formatting and fenced code parsing |
| `localization` | UTF-8 catalogs and account-local language selection |
| `browser` | Kotlin/Wasm host boundary |
| `webview` | Embedded document API, Apple WKWebView and browser iframe adapters |

The modules use their own runtime and do not depend on Jetpack Compose or Koin.
Packages remain under `com.mcal`.

Public types and default factories belong in `commonMain`; host drivers are an
implementation detail. New APIs must preserve ownership, cancellation and error
semantics across targets. Platform limitations must be exposed as capabilities
or typed errors without requiring platform-specific application code. Existing
graphics, text, file and system host entry points are still being consolidated
under this contract.

JitPack publishes the Kotlin libraries for all declared targets. Native binaries
are distributed as versioned Maven ZIP archives. APIs remain under development
before the first stable release.

Android arm64/x64 have a built-in window host, wgpu rendering, bundled fonts,
normalized input and lifecycle ownership. The application plugin generates the
launcher and packages the native engines. The Android host also supplies software keyboard/IME composition, selection and
plain-text clipboard operations. The plugin packages its SDK-owned system editor
and JNI keep rules; applications still use the common text-field API.
Android also supplies the first default camera and microphone drivers: Camera2
preview, JPEG capture, AAC-LC/M4A voice and H.264/AAC/MP4 video recording. The plugin declares the
requested access and packages the native driver; the application uses
`window.capture` and application storage from common code. See
[capture usage and current limitations](capture/README.md).
Default capture drivers for Linux, Windows and Apple hosts, and other system
services, remain unfinished.
The SDK also has a browser window host using the same
common application screen API. Its plugin generates the Wasm entrypoint, page
and runtime resource packaging from `applicationFactory`. It selects WebGPU,
with automatic WebGL2 fallback, and supplies native browser text editing,
clipboard, input and window lifecycle handling.
The browser window also supplies camera preview, JPEG and streamed microphone/video
recording through the same `window.capture`. It negotiates a supported container;
application code uses `recordingExtension(kind)` rather than choosing an OS format.
In Auto mode, a lost WebGPU context recovers on WebGL2 without recreating the
application. Snapshot reads wait for recovery and discard an obsolete device's result.

Published target KLIBs and native binaries do not by themselves prove that all
OS integrations are ready. Those drivers belong in NativeKit rather than in
application-specific adapter implementations.

## Use from Gradle

Add JitPack to the application's `settings.gradle.kts`:

```kotlin
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        maven("https://jitpack.io") {
            content { includeGroup("com.github.timscriptov.nativekit") }
        }
    }
}
```

Use the same published version for every NativeKit module. For example, in a
Kotlin Multiplatform module's `build.gradle.kts`:

```kotlin
val nativeKit = "0.1.0-alpha.19"
kotlin.sourceSets.getByName("commonMain").dependencies {
    implementation("com.github.timscriptov.nativekit:ui:$nativeKit")
    implementation("com.github.timscriptov.nativekit:rhi:$nativeKit")
    implementation("com.github.timscriptov.nativekit:di:$nativeKit")
    implementation("com.github.timscriptov.nativekit:navigation:$nativeKit")
    implementation("com.github.timscriptov.nativekit:viewmodel:$nativeKit")
    implementation("com.github.timscriptov.nativekit:io:$nativeKit")
    implementation("com.github.timscriptov.nativekit:zip:$nativeKit")
    implementation("com.github.timscriptov.nativekit:qr:$nativeKit")
}
```

The published variant metadata selects the target KLIB. Applications using native
rendering also package the matching `runtime-<target>@zip`, fonts and licenses as
described below. The Android, Linux and browser application plugins handle that
packaging for their hosts. Other hosts still need explicit packaging tasks;
adding a Kotlin module dependency
alone does not embed a shared library or an Apple static archive.

Use semantic release tags for browser applications. A full Git hash can be
converted into an invalid npm version when Kotlin imports a Wasm library's
JavaScript resources. The ZIP and QR common APIs have been verified in a fresh
Maven-only consumer at `0.1.0-alpha.4`: seven tests on Linux and the same seven
tests in Chrome. This verifies those components, not the unfinished system hosts.

## Android application

The standalone [hello sample](samples/hello) uses the published
`0.1.0-alpha.19` SDK. Its only application source is in `commonMain`.
NativeKit supplies the NativeActivity entrypoint, manifest, native window,
rendering, fonts, normalized input, system text editing, clipboard and lifecycle.
No application-owned Android adapter is required for these features.

Configure the plugin and dependency repositories in `settings.gradle.kts`:

```kotlin
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
        maven("https://jitpack.io")
    }
    resolutionStrategy.eachPlugin {
        if (requested.id.id == "com.mcal.nativekit.application") {
            useModule("com.github.timscriptov.nativekit:gradle-plugin:${requested.version}")
        }
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}
```

Apply the plugin in `build.gradle.kts`:

```kotlin
plugins { id("com.mcal.nativekit.application") version "0.1.0-alpha.19" }
nativekit {
    applicationFactory.set("com.example.HelloApplication")
    applicationId.set("com.example.hello")
    label.set("Hello")
}
```

Implement the application in `src/commonMain/kotlin/com/example/HelloApplication.kt`:

```kotlin
package com.example

import com.mcal.platform.ApplicationWindow
import com.mcal.platform.NativeKitApplication

class HelloApplication : NativeKitApplication {
    override fun create(window: ApplicationWindow) {
        window.setContent { Text("Hello, NativeKit") }
    }
}
```

`window.scope` inherits the lazy `window.audio` and `window.media` owners.
Media runtimes opened in that scope belong to the window, including pending file
opens and seeks. Destruction joins Media cleanup before Audio teardown and
`application.closed()`. See [Media](media/README.md) for usage and current driver
packaging requirements.

Use JDK 17, Gradle 8.14.4 and Android SDK 36. The plugin pins NDK
`28.2.13676358`; Android API 26 is the minimum. Set `ANDROID_HOME` or add
`sdk.dir` to the application's ignored `local.properties`. From this repository:

```sh
./gradlew -p samples/hello assembleDebug
```

A fresh public Maven consumer at `0.1.0-alpha.11` built a signed APK with ordinary,
multiline and password fields from one common application source. Both ARM64
and x86_64 entrypoints, runtime/font/license packaging, APK signature and
16 KiB alignment passed inspection. R8 was enabled; all fourteen JNI methods
retained their names and descriptors in the APK. Shared UI/input and editor
protocol tests passed. No physical device execution has been verified. This plugin uses
Kotlin/Native Android targets; the Kotlin Gradle plugin currently emits its
missing `androidTarget()` warning for this Native-only arrangement.

At `0.1.0-alpha.14`, a separate public-Maven capture application built from one
common source file with photo, voice and video controls and no application-owned
system adapters. Both native ABIs, automatic capture/runtime packaging, permission
declarations, signature, licenses and 16 KiB alignment passed inspection. R8
retained all 24 JNI methods. Capture lifecycle, native recording logic and
packaging passed 49 tests. Both Android targets and the browser host compiled
with the common recording-container query. Camera/microphone/codec execution
and A/V synchronization on a physical Android device remain unverified.

## Linux application

`com.mcal.nativekit.desktop` supplies Linux x64 and arm64 launchers. The application
implements the same `NativeKitApplication` in `commonMain` as Android and browser
applications; it does not supply SDL callbacks, a canvas, input translation or a
font adapter. The SDK owns the event loop, window, wgpu surface, text/IME input,
clipboard, mouse/touch/precise scroll and controller input, visibility lifecycle
and application coroutine cleanup. Auto selects the recommended native backend;
GPU-loss recovery can fall back from Vulkan to OpenGL while retaining the scene.

Use the same plugin repository mapping as the browser setup below, matching
`com.mcal.nativekit.desktop` to the `gradle-plugin` implementation module. Then:

```kotlin
plugins { id("com.mcal.nativekit.desktop") version "0.1.0-alpha.19" }
nativekit {
    applicationFactory.set("com.example.HelloApplication")
    label.set("Hello")
    windowWidth.set(1080)
    windowHeight.set(720)
}
```

`installNativeKitLinuxX64Debug` produces `build/install/linuxX64/debug/` with the
executable, pinned Rust runtime, fonts and licenses. `runDebugExecutableLinuxX64`
runs that installation. Replace `LinuxX64` with `LinuxArm64` for ARM64 and `Debug`
with `Release` for optimized builds. The installed executable locates resources
beside itself, independently of its working directory.

A separate Linux x64 application consuming `0.1.0-alpha.19` from JitPack used
only `commonMain` application source. It passed visible rendering, pointer/text
input, resize/state retention, awaited close, QR encoding/recognition, ZIP
write/read/CRC and application storage checks. Its installed executable ran from
another directory without `LD_LIBRARY_PATH`, local SDK sources or application
system adapters. Execution used an X11 virtual desktop and a software GPU.

Linux requires a system SDL2 runtime version 2.26 or newer, plus the selected
GPU/display drivers. SDL2 development headers are not needed to build consumers.
The host handles X11 and Wayland surface descriptors. Native swapchain dimensions
retain the actual drawable size; readback has a separate 64 MiB limit.
Local checks exercise an X11 window, native rendering, Unicode text, resize/state
retention, explicit OpenGL and awaited cancellation finalizers. Both architectures
compile; ARM64 execution, Wayland session execution and GPU-loss execution remain unverified.
Apple launchers and Linux capture/system services remain unfinished.

## Windows application

The desktop plugin also generates a Windows x64 entrypoint from the same
`commonMain` application factory. `installNativeKitMingwX64Debug` stages a GUI
executable with the pinned engine and official SDL2 DLLs beside it, plus fonts
and licenses under `resources/`. The SDK owns the event loop, Win32 surface,
Unicode resource paths, DPI scaling, text/IME input, clipboard and controller
input. Auto selects DirectX 12, with Vulkan and OpenGL recovery options.

Windows host sources compile on the Linux cross compiler. Win64 SDL structure
layouts match the official headers; Linux host regression and Windows launcher
and packaging tests pass. A separate application with only `commonMain` source
consumed the staging Maven artifacts and produced a Win64 GUI executable with
both pinned DLLs, five fonts and their notices. The executable imports only
Kernel32 and the system C runtime. Execution on Windows remains unverified.
These Windows desktop plugin changes are newer than the verified
`0.1.0-alpha.19` release above.

## Browser application

Use the same `NativeKitApplication` class shown above. The browser plugin supplies
the canvas, renderer, fonts, input and generated entrypoint; application source
stays in `commonMain`.

Configure `settings.gradle.kts`:

```kotlin
pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal(); maven("https://jitpack.io") }
    resolutionStrategy.eachPlugin {
        if (requested.id.id.startsWith("com.mcal.nativekit.")) {
            useModule("com.github.timscriptov.nativekit:gradle-plugin:${requested.version}")
        }
    }
}
dependencyResolutionManagement {
    repositories { mavenCentral(); maven("https://jitpack.io") }
}
```

Use the default Gradle repository policy here. Kotlin/Wasm adds its Node.js and
Yarn distribution repositories during tool setup; `FAIL_ON_PROJECT_REPOS` blocks
these automatic downloads.

In `build.gradle.kts`:

```kotlin
plugins { id("com.mcal.nativekit.browser") version "0.1.0-alpha.19" }
nativekit {
    applicationFactory.set("com.example.HelloApplication")
    label.set("Hello")
}
```

Run `./gradlew wasmJsBrowserDevelopmentRun` for development or
`./gradlew wasmJsBrowserDistribution` for deployable files. Serve the entire
`build/dist/wasmJs/productionExecutable/` directory over HTTPS, or localhost
during development. Renderer/text engines, fonts and their licenses are included
automatically. Adding matching `qr`, `zip` or `media` dependencies also includes their
browser engines. Browser-only builds require JDK 17 and no Android SDK; both
NativeKit application plugins may also coexist in an Android-enabled project.

On the current source branch, Media's resource bundle is built from its locked
Rust sources with Asyncify, worker modules, dependency notices and the modified
MPL core source. The browser plugin follows transitive SDK dependencies and checks
that the selected decoder resources are complete. Applications consume the ready
resource JAR; Rust/Binaryen are needed only to [build the SDK itself](media/README.md).
These Media changes have not been published yet.

A fresh Maven-only application at `0.1.0-alpha.15`, with one common source file
and no application platform adapters, passed camera preview, JPEG capture,
voice/video recording, pause/resume, file decoding and device shutdown in two
Chrome scenarios: WebGPU and automatic WebGL2 fallback. The generated launcher,
runtime assets and fonts came from the published SDK dependencies.
WebGPU presentation used a visible Chrome window with Vulkan SwiftShader;
WebGL2 passed headless with the default software driver. Default ANGLE software
WebGPU presentation returned blank output with SharedImage allocation errors
in both visible and headless Chrome. Physical GPUs, Android capture devices and
Apple browsers remain unverified. Earlier launcher checks at `0.1.0-alpha.9`
also cover text input, QR/ZIP, storage and failed-font/application-Wasm retry
under a nested URL.

The current capture/window checks pass 83 tests across Linux and Chrome, including
real JPEG and media encoding/decoding with synthetic camera/microphone devices,
background teardown, automatic pixel resolution and GPU-loss recovery. Run browser
checks with Chrome installed:

```sh
./gradlew :capture:wasmJsBrowserTest :io:wasmJsBrowserTest :platform:wasmJsBrowserTest \
  -PdevTarget=wasmJs -PcaptureBrowserTests=true -PioBrowserTests=true \
  -PbrowserHostTests=true --no-daemon --max-workers=1
```

The test tasks supply their synthetic-device profiles and fetch checksum-pinned
renderer/text resources. Test configuration and runtime assets are tracked inputs,
so changing them invalidates the previous result. Physical Android capture remains
unverified.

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

`AsyncCloseable` in `runtime-core` is the shared disposal protocol for I/O and DI.
`ResourceOwner` closes explicitly registered resources in reverse order and waits
for every close, including after cancellation or another resource's failure.
Owners form an acyclic graph; they do not create background jobs or global state.

## Byte streams and files

`io` provides suspending `Source`/`Sink` and `RandomAccessSource`/`RandomAccessSink`.
`FileSystem.applicationData(applicationId)` selects application storage on every
declared target, including browser OPFS. It supports portable relative paths,
file metadata, directory creation, streaming enumeration and deletion of files
or empty directories. The Android application host supplies its private system
directory automatically. See [I/O](io/README.md) for the common API and platform
storage rules. A fresh Maven-only consumer at `0.1.0-alpha.7` passed the same
four filesystem conformance scenarios on Linux and in Chrome, using only common
test code and the published dependency.

Stream adapters have independent cursors and explicit ownership. `copyTo` uses a
bounded buffer and a caller-supplied byte limit; `use` awaits cleanup and preserves
the original failure if closing also fails. Native files support 64-bit offsets
and Unicode paths. Browser adapters read Blob ranges and write through granted
File System Access/OPFS handles. The host controls permissions and file locations.

Browser close commits a file transaction; flush commits and reopens it. An I/O
call that fails or is cancelled aborts that transaction. Normal `use` cleanup
commits the prefix already written, rather than rolling back the whole operation.
See [I/O](io/README.md) for ownership and bounded-memory examples.

## Renderer

`renderer` contains the Rust/wgpu frame graph and shared WGSL pipelines for
rounded shapes, image textures, glyph masks and a blurred glass backdrop.
It renders into an offscreen texture and presents through the same pipeline
on native surfaces. Presentation preserves encoded RGB on unorm and sRGB
swap chains.

The Rust renderer also runs in browsers, selecting WebGPU first and WebGL2 as
the fallback. It owns canvas reservations, suspension, context loss and bounded
asynchronous pixel snapshots, using the same frame graph and shaders. See
[`renderer/tests/browser`](renderer/tests/browser/README.md) for executable
pixel and presentation checks. `WgpuContext.open()` creates an offscreen context
through the same Kotlin API on Native and Wasm; `readSnapshot()` owns its pixels
and captures the dimensions before suspending. A cancelled browser read releases
its snapshot without closing the renderer. The browser application plugin supplies
the default host and packages its runtime resources automatically.

```kotlin
val context = WgpuContext.open(width = 640, height = 480)
try {
    context.render(0xff102030.toInt(), listOf(
        WgpuQuad(Rect(20f, 20f, 120f, 60f), 0xff3388ff.toInt(), radius = 12f)
    ))
    val snapshot = context.readSnapshot()
    // snapshot.width, snapshot.height and snapshot.pixels describe this frame.
} finally {
    context.close()
}
```

Context creation, drawing and close stay on the GPU owner thread/event loop.
Native readback runs synchronously on that owner; browser readback suspends and
allows subsequent rendering or resize while the snapshot is pending. The snapshot
and image upload limit is 64 MiB per operation.

Acceleration is nullable: `true` means known hardware, `false` means known software,
and `null` means the driver cannot classify the device. Native ABI 1 provides only
a known-hardware bit, so a clear bit is reported as unknown. WebGL2 and desktop
OpenGL have distinct backend identifiers.

Browser runtime resources must be served from
`nativekit/renderer/0.1.0-alpha.1/` relative to the document base URL. The bridge
and Wasm engine verify browser ABI 1 before opening a GPU context.
The [renderer runtime archive](https://github.com/timscriptov/nativekit/releases/tag/renderer-wasm-0.1.0-alpha.1)
contains the engine, bridge, checksums and dependency notices. The `rhi`
publication includes these files in its `wasm-resources` classifier starting
with SDK `0.1.0-alpha.9`. The browser plugin packages them automatically.

Automatic native selection tries hardware adapters in platform order before
trying unclassified devices and then known software adapters. An explicit backend
or software request preserves
the caller's choice. Each discarded probe releases its native surface before
the next backend accesses the window.

The native C interface is declared in `renderer/include/nativekit_renderer.h`.
Contexts belong to their creating thread; IDs are never reused. Frame commands
are batched, uploads are copied before returning, and errors stay inside the ABI.
`NK_RETRY` requests a later frame; `NK_SUSPENDED` skips drawing until the surface
resumes. Detach before destroying a native window, keep its display connection
alive until context destruction, and explicitly attach a replacement window.
Resizing a detached context cannot revive its destroyed surface.

Build with the pinned Rust toolchain:

```sh
cargo rustc --locked --manifest-path renderer/Cargo.toml --lib --crate-type cdylib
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

`runtime` source bundles the independently usable graphics, text, QR, ZIP, networking,
audio and media crates into one native binary. Network/audio/media source changes await a future
SDK release; the existing pinned runtime archives are unchanged. Build it with
`cargo build --locked --manifest-path runtime/Cargo.toml`
and pass the same library path to their typed factories. The loaders validate the runtime ABI and resolve
entry points through `nk_runtime_lookup`. The combined static archive includes
one Rust runtime, rather than linking independent Rust static libraries.

Native archives are published as `runtime-linuxx64`, `runtime-linuxarm64`,
`runtime-androidnativearm64`, `runtime-androidnativex64`, `runtime-mingwx64`,
`runtime-iosarm64`, `runtime-iossimulatorarm64`, `runtime-macosarm64` and
`runtime-macosx64` in the same JitPack group and version as the Kotlin modules.
Resolve them in a separate Gradle configuration with `@zip`, then unpack them
with a `Sync` task. They are native binaries, not Kotlin compilation dependencies.

Each archive contains `lib/`, C headers, `runtime.properties` and dependency
licenses. Apple archives also include `linker-options.txt`. Android packaging
places `libnativekit_runtime.so` in its ABI directory; Linux and Windows hosts
ship the shared library beside their application libraries. Apple applications
link the archive and retain/export `nk_runtime_lookup` for the typed loaders.
The archive manifest pins a public source revision and SHA-256 values; the
publication task verifies each downloaded archive before publishing it.

Image and glyph-atlas caches enforce byte budgets before allocating resources.
Clipped glyphs consume no atlas slots. Current-frame resources cannot be evicted
while earlier commands still reference them. If a visible frame exceeds its
budget, `WgpuResourceLimitException` lets the host reduce media quality and retry.

Call `WgpuGraphicsDevice.clearContentCaches()` between frames when changing the
account or document owner. It releases text layouts, images and glyph-atlas pages
while retaining the GPU context and the borrowed font engine. Image cache versions
include the source resource identity as well as the frame serial.

## Fonts and input

`text` is independent of the GPU. Its Rust library uses cosmic-text to shape and
rasterize explicitly registered fonts; the Kotlin API reports UTF-16 positions,
grapheme boundaries, bidi carets and selection rectangles. `WgpuGraphicsDevice`
uses those layouts for both measurements and GPU glyph placement. It owns its
renderer kernel and borrows the text engine from the surrounding owner.

Available since `0.1.0-alpha.8`, `TextRuntime.open()` asynchronously loads the
native or browser driver through
the same common API. `runtime.create(fonts, locale)` synchronously creates an
independent engine on its owner thread. A runtime can supply engines to editor
workers; close each engine on its creating thread. Closing the runtime prevents
new creation and leaves existing engines usable. `TextEngine.open(fonts)` is a
convenience factory for one independently owned engine.

```kotlin
val runtime = TextRuntime.open()
try {
    val rasterizer = TextRasterizer { runtime.create(fonts, "ru") }
    // Each rasterize operation owns its engine on the calling worker thread.
    val pixels = rasterizer.rasterize("Hello", 48, 0xff000000.toInt())
} finally {
    runtime.close()
}
```

Bundled fonts and their OFL licenses are in `text/src/resources/fonts`; the
`text` publication includes a `resources` classifier JAR. Hosts register the
fonts before creating layouts and ship the separately built native library.
Browser applications also unpack `text:<version>:wasm-resources@jar`, containing
the Rust/Wasm code, loaders and dependency licenses. Merge both resource JARs
into the web assets directory, excluding `META-INF/**`; their paths are `fonts/`
and `nativekit/text/`. The text loader uses the latter path by default. Font bytes
are explicit inputs to the common API. Native applications need the matching
runtime ZIP and the font resources; they do not need the Wasm resources JAR.

A fresh Maven-only consumer at `0.1.0-alpha.8` passed four common text conformance
tests on Linux and the same four in Chrome. It uses the published native runtime,
Wasm resources and font bytes, with no platform-specific test source or source
substitution. Rendering integration passed CPU/GPU pixel comparisons through
Vulkan, and the image editor uses the same owned runtime factory.

```sh
cargo test --locked --manifest-path text/native/Cargo.toml
cargo rustc --locked --manifest-path text/native/Cargo.toml --lib --crate-type cdylib
NATIVEKIT_TEXT_LIBRARY="$PWD/text/native/target/debug/libnativekit_text.so" \
NATIVEKIT_FONT_DIRECTORY="$PWD/text/src/resources/fonts" \
  ./gradlew :text:linuxX64Test -PtextTests=true
```

`InputDispatcher` normalizes key repeats, tracks pressed input and synthesizes
releases when focus or a device is lost. Scoped listeners route modal input
before lower-priority consumers. Platform hosts submit logical key, pointer,
IME, scroll and controller events; `KeyMaps` translates common platform codes.
`UiInputController` connects a dispatcher to a scene. Close it when its UI owner
is disposed and advance its controller navigation while `needsFrame` is true.

## Image editing

`ImageEditor.render` exports a new image from an immutable `EditSpec`; it never
writes into the source photo. The editor supports crop, rotation, perspective,
color adjustments, curves, selective blur, drawing and transformed layers.
`EditHistory` keeps a bounded undo stack and shares immutable layer buffers.
Long pixel operations accept cancellation checkpoints.

`TextRasterizer` receives a `() -> TextEngine` factory from the host, so the
editor uses the same registered fonts and shaping as screen rendering. Each
operation creates and closes its font owner on the calling thread; it retains
no native handles between edits. Text is fitted into a bounded image instead
of truncating long labels. Run it on the editor's worker dispatcher.

## Pagers and refresh

`HorizontalPager` and `VerticalPager` share the lazy list runtime. Pages fill the
container or use `PageSize.Fixed`. A `PagerState` reports the current page,
settled page and fractional offset. Stable keys preserve the page after data
insertions; resizing preserves its position. Touch cancellation settles without
activating page contents. Hosts drive `animateScrollToPage` through scene frames.

```kotlin
val pages = rememberPagerState(pageCount = { photos.size })
HorizontalPager(pages, key = { photos[it].id }) { page ->
    Photo(photos[page])
}
```

`PullToRefreshBox(isRefreshing, onRefresh)` delegates ordinary scrolling to its
children and consumes only downward movement remaining at their top boundary.
The application owns the refresh operation. Its default indicator uses a
progress line and the skeleton wave; applications may supply their own indicator.

## Embedded documents

`AppleWebView` owns a WKWebView. Attach its `nativeView` to the owner's platform
view and close it before disposing that owner. It supports navigation policy,
private browsing, state observation and cancellable JavaScript evaluations.

`BrowserWebView` attaches an iframe to an existing mount element. Browser CSP,
framing, origin and cookie rules apply. Local HTML uses an opaque sandbox origin;
remote documents can reject framing. History, user-agent changes, private
sessions and interception of in-frame navigation are unavailable in this adapter.
Script evaluation is subject to origin rules. Stopping a load detaches its iframe;
reloading recreates the last explicitly requested document.

Linux, Windows and Android native WebView adapters and UI surface ownership are
still in progress. Apple adapters have been cross-compiled as KLIBs; their final
application linking and device execution require platform validation.

## QR codes

Add `com.github.timscriptov.nativekit:qr` at the same revision as other modules.
Native hosts use the matching runtime ZIP. Browser hosts unpack the QR resource
JAR and load the Wasm code lazily; each camera or operation owns a separate codec.
The library handles pixels and owned results, without camera permissions or URL
actions. See [QR usage and ownership](qr/README.md).

## ZIP archives

`ZipRuntime.open()` selects the native or browser implementation. Archive input
and output use the same asynchronous `io` interfaces on both platforms. Ownership,
streaming, CRC verification and cancellation are described in [ZIP](zip/README.md).
Browser applications also package the ZIP resources JAR. When merging resources
from several JARs, exclude `META-INF/**` while preserving the `nativekit/` asset
directories.

## License

MIT for the library source. Bundled fonts retain their individual OFL licenses.
The Fluent Emoji artwork retains its upstream MIT license in
`emoji/src/resources/emoji/LICENSE-Fluent-Emoji.txt`.
Source provenance is recorded in the corresponding modules.
