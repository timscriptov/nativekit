# NativeKit application plugin

Published as `com.github.timscriptov.nativekit:gradle-plugin:0.1.0-alpha.8`.
See the [application setup](../README.md#android-application) and standalone
[hello sample](../samples/hello).

The Android plugin generates the NativeActivity entrypoint and manifest, builds
the Kotlin/Native shared libraries and packages the matching Rust runtime,
font assets and dependency licenses. Application screens implement
`NativeKitApplication` in `commonMain`; they do not supply a graphics canvas,
input adapter or Android window host.

The plugin uses Kotlin 2.4.21, AGP 8.13.2, JDK 17, Android SDK 36 and NDK
28.2.13676358. It supports
`arm64-v8a` and `x86_64`, with Android API 26 as the minimum. Runtime archives are
checked against the SHA-256 values embedded in the plugin before extraction.

Repository configuration belongs in the application's settings, including when
`RepositoriesMode.FAIL_ON_PROJECT_REPOS` is enabled. Both plugin and dependency
resolution need Maven Central and JitPack; AGP also needs Google's Maven
repository. Configure the plugin ID through `pluginManagement` using the
`com.github.timscriptov.nativekit:gradle-plugin:<sdk-version>` implementation
module. Use the same semantic SDK release for the plugin and its libraries.

The extension requires `applicationFactory`, the qualified name of a public
commonMain application class with a no-argument constructor. It also exposes
`applicationId`, `label`, `versionName`, `versionCode` and `androidAbis`.

The default manifest describes a new NativeKit application. A fresh Maven-only
consumer built a signed APK for both ABIs with only common application source.
Plugin generation and packaging tests passed; the APK passed signature,
entrypoint, runtime/font/license and 16 KiB alignment checks. Physical device
execution has not been verified.

Integration with an existing custom Android manifest, IME,
camera/microphone permissions and the remaining system drivers is unfinished.
Desktop launchers are separate remaining work. The Kotlin Gradle
plugin currently warns about a missing `androidTarget()` because this plugin
uses Android Native targets rather than an Android/JVM target.

## Browser launcher in development

The `browser-wgpu` branch adds `com.mcal.nativekit.browser` to this plugin module.
It is not included in the published `0.1.0-alpha.8` SDK. Configure the plugin ID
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

Use `wasmJsBrowserDevelopmentRun` to open a development server and
`wasmJsBrowserDistribution` for deployable files. All files in the distribution
directory must be served together, including `nativekit/` and `fonts/`.

Verification includes eight packaging/plugin tests, nineteen browser host tests
and a separate application built from an isolated local Maven repository with
only common application source. The application exercised rendering, pointer
and Unicode text input, QR/ZIP engines, application storage and retry after
failed font or application Wasm downloads under a nested URL path. WebGPU
presentation was checked in a visible Chrome window and automatic WebGL2
fallback in headless Chrome, using software GPUs. This is producer verification;
a fresh JitPack consumer and physical device checks are still required.
