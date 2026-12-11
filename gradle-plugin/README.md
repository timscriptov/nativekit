# NativeKit application plugin

Published as `com.github.timscriptov.nativekit:gradle-plugin:0.1.0-alpha.11`.
See the [application setup](../README.md#android-application) and standalone
[hello sample](../samples/hello).

The Android plugin generates the NativeActivity entrypoint and manifest, builds
the Kotlin/Native shared libraries and packages the matching Rust runtime,
font assets and dependency licenses. It also supplies the system Activity/editor
for IME and clipboard access, with generated JNI keep rules for R8. Application screens implement
`NativeKitApplication` in `commonMain`; they do not supply a graphics canvas,
input adapter or Android window host.

The plugin uses Kotlin 2.4.21, AGP 8.13.2, JDK 17, Android SDK 36 and NDK
28.2.13676358. It supports
`arm64-v8a` and `x86_64`, with Android API 26 as the minimum. Runtime archives are
checked against the SHA-256 values embedded in the plugin before extraction.

Android repository configuration belongs in the application's settings, including when
`RepositoriesMode.FAIL_ON_PROJECT_REPOS` is enabled. Both plugin and dependency
resolution need Maven Central and JitPack; AGP also needs Google's Maven
repository. Configure the plugin ID through `pluginManagement` using the
`com.github.timscriptov.nativekit:gradle-plugin:<sdk-version>` implementation
module. Use the same semantic SDK release for the plugin and its libraries.

The extension requires `applicationFactory`, the qualified name of a public
commonMain application class with a no-argument constructor. It also exposes
`applicationId`, `label`, `versionName`, `versionCode` and `androidAbis`.
`camera`, `microphone` and `notifications` default to `false`; enable the access
the application uses to include its manifest permission. Permission dialogs are
requested at runtime through SDK services, with one shared Android dialog queue.
Document picking, dropped files and audio focus are packaged with the host.

The default manifest describes a new NativeKit application. A fresh Maven-only
consumer built a signed APK for both ABIs with only common application source.
Plugin generation and packaging tests passed; the APK passed signature,
entrypoint, runtime/font/license and 16 KiB alignment checks. Physical device
execution has not been verified.

Integration with an existing custom Android manifest and some remaining system
drivers is unfinished. The Kotlin Gradle
plugin currently warns about a missing `androidTarget()` because this plugin
uses Android Native targets rather than an Android/JVM target.

## Desktop and Apple launchers

`com.mcal.nativekit.desktop` generates entrypoints for `linuxX64`, `linuxArm64`,
`mingwX64`, `macosArm64`, and `macosX64`
from the same `nativekit.applicationFactory` common application class. It does
not apply AGP or require an Android SDK. The plugin installs the pinned Rust
runtime, fonts and notices beside each executable and checks the runtime archive
SHA-256 before extraction. It shares configuration with the Android/browser
plugins.

Use `installNativeKitLinuxX64Debug` or `installNativeKitLinuxArm64Release` to
produce an installation; the corresponding Kotlin `run…Executable…` task runs
that installation. SDL2 2.26+ is a system runtime prerequisite; no SDL2 development
headers or application platform sources are needed. Windows installation stages
the SDL and runtime DLLs beside the executable. macOS produces an explicitly
unsigned `NativeKit.app` through tasks such as `assembleNativeKitMacosArm64ReleaseUnsigned`;
its runtime and SDL dylibs live in `Contents/Frameworks`, with fonts in
`Contents/Resources`. The SDK host's executable-relative paths are provided by
relative bundle symlinks. `signNativeKitMacosArm64Release` signs a separate copy
only when `nativekit.appleSigningIdentity` is supplied.

macOS executables retain the exact staged Root dylib as a required load dependency,
using `-needed_library` and required imports of `nk_runtime_lookup` and
`nk_runtime_abi_version`. Before native linking, an Xcode inspection task verifies
the producer install name is `@rpath/libnativekit_runtime.dylib` and checks its
defined Root ABI exports. The executable's `@executable_path/../Frameworks` rpath resolves the
bundled copy; no build-directory load path or alternate Root search fallback is
introduced. Both Debug and Release link tasks depend on checksum-verified staging
and track the dylib bytes as an input. Bundle assembly copies that dylib, and
signing signs the nested dylibs before the separate app copy. iOS continues to
force-load the static Root archive and export its process lookup entrypoints.
All Apple linker arguments are separate raw `ld` tokens, so spaces and commas in
staged paths are preserved. Artifact resolution remains deferred until the tasks
need inputs. Actual macOS linking, load commands, process-root lookup and signed
bundle execution still need fresh Apple artifact and hardware validation; old
published pins are not upgraded by this source change.

Generated Android, browser, desktop and iOS entrypoints wrap the common application
with the configured `applicationId` and the default public asset namespace. An
application may supply its own account namespace through `ApplicationIdentity`;
its ID must agree with the generated ID. The Android SDK host initializes private
file and secret storage, and the launcher packages the SDK secure-storage Java
helper and its JNI keep rules.

Set `nativekit.webView` to true to package the matching pinned Android, Linux or
Windows native WebView helper. On Linux this selects the GTK host by default;
`linuxHost` can be `gtk` or `auto`. Explicit `linuxHost=sdl` with WebView enabled
is rejected because the SDL host cannot embed the GTK view. A default SDL-only
application does not resolve or stage the helper or require GTK/WebKit libraries.
Android helper builds use `libc++_shared.so` from the exact NDK revision recorded
in the artifact and retain the NDK notice; duplicate app-provided C++ runtimes
must be resolved explicitly. Linux WebView needs the matching GTK/WebKitGTK
system runtime, and Windows needs the Microsoft WebView2 Runtime and any external
loader noted by the artifact. Apple and browser WebViews use their native SDK
adapters without this helper ZIP. A requested helper without a trusted SDK pin
fails rather than downloading an unverified binary.

`com.mcal.nativekit.apple` generates an iOS UIKit delegate, entrypoint and
`Info.plist` from the same common application factory for `iosArm64` and
`iosSimulatorArm64`. Use `generateNativeKitIOSLauncher` to inspect generated
sources on any host. Tasks such as `assembleNativeKitIosSimulatorArm64DebugUnsigned`
produce unsigned bundles on macOS with Xcode; `signNativeKitIosArm64Release`
requires an explicit signing identity, development team and matching provisioning
profile. Set `camera` and `microphone` flags only when needed and provide the
corresponding `cameraUsageDescription` and `microphoneUsageDescription`.
`iosMinimumVersion` defaults to 13.0 and `macosMinimumVersion` to 11.0. Optional
`macosSdlArchive` and `macosSdlSha256` override the SDK's matching pinned SDL ZIP.
Signing verifies the local signature and profile identity; installation and
execution on Apple hardware still require separate validation. Apple linking,
assembly and signing fail explicitly without macOS and Xcode.

These Apple launcher and packaging sources have not yet been validated against
fresh Apple runtime artifacts or on Apple hardware. Existing pinned archives are
inputs, not evidence that they contain the current source changes. See
[Linux setup](../README.md#linux-application).

## Browser launcher

SDK `0.1.0-alpha.9` adds `com.mcal.nativekit.browser` to this plugin module.
Configure the plugin ID
through the same implementation module as the Android plugin. It can be applied
alone or alongside `com.mcal.nativekit.application`; both share the `nativekit`
extension and `applicationFactory`.

The browser plugin creates a `wasmJs` executable, generates its entrypoint and
HTML page, and includes the matching renderer, text engine, fonts and licenses.
QR and ZIP engines are included when those modules are present in the selected
Wasm dependency graph. Every NativeKit dependency must match the plugin version.
Applications provide their screen in `commonMain`, without a Wasm source set,
canvas setup, resource extraction tasks or JavaScript bootstrap. Browser-only
projects do not apply AGP or require an Android SDK. The SDK owns the startup
loading state, error message and retry action.

Use the default Gradle repository policy for browser applications. Kotlin/Wasm
adds Node.js/Yarn distribution repositories while preparing its tools, so
`FAIL_ON_PROJECT_REPOS` prevents those automatic downloads. The complete
[browser setup](../README.md#browser-application) uses the tested repository policy.

Use `wasmJsBrowserDevelopmentRun` to open a development server and
`wasmJsBrowserDistribution` for deployable files. All files in the distribution
directory must be served together, including `nativekit/` and `fonts/`.

Verification includes eight packaging/plugin tests, nineteen browser host tests
and a fresh application built from public JitPack dependencies at
`0.1.0-alpha.9`, with only common application source. The application exercised rendering, pointer
and Unicode text input, QR/ZIP engines, application storage and retry after
failed font or application Wasm downloads under a nested URL path. WebGPU
presentation was checked in a visible Chrome window and automatic WebGL2
fallback in headless Chrome, using software GPUs. Physical device checks
are still required.

At `0.1.0-alpha.15`, a separate public-dependency application also verifies the
default browser camera/microphone driver using only common application source:
preview, JPEG, voice/video encoding and decoding, pause/resume and ended device
tracks after shutdown. WebGPU presentation uses visible Chrome with Vulkan
SwiftShader; WebGL2 passes headless with its default software driver. Default
ANGLE software WebGPU presentation returned blank output in this environment.
These are synthetic-device checks, not physical camera or GPU validation.
