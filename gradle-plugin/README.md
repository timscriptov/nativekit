# NativeKit application plugin

This module is under development. It is not part of a verified SDK release yet.

The Android plugin generates the NativeActivity entrypoint and manifest, builds
the Kotlin/Native shared libraries and packages the matching Rust runtime,
font assets and dependency licenses. Application screens implement
`NativeKitApplication` in `commonMain`; they do not supply a graphics canvas,
input adapter or Android window host.

The plugin uses Kotlin 2.4.21, AGP 8.13.2, JDK 17 and Android SDK 36. It supports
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

The default manifest describes a new NativeKit application. Integration with an
existing custom Android manifest, IME, camera/microphone permissions and the
remaining system drivers still needs verification before this plugin is ready
for release. Desktop and browser launchers are separate remaining work.
