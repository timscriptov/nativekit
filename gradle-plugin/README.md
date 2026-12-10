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

## Linux desktop launcher

`com.mcal.nativekit.desktop` generates entrypoints for `linuxX64` and `linuxArm64`
from the same `nativekit.applicationFactory` common application class. It does
not apply AGP or require an Android SDK. The plugin installs the pinned Rust
runtime, fonts and notices beside each executable and checks the runtime archive
SHA-256 before extraction. It shares configuration with the Android/browser
plugins.

Use `installNativeKitLinuxX64Debug` or `installNativeKitLinuxArm64Release` to
produce an installation; the corresponding Kotlin `run…Executable…` task runs
that installation. SDL2 2.26+ is a system runtime prerequisite; no SDL2 development
headers or application platform sources are needed. Windows and Apple desktop
launchers remain unfinished. See [Linux setup](../README.md#linux-application).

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
