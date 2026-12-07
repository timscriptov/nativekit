# Hello NativeKit

A standalone application using the published `0.1.0-alpha.9` SDK. Application
code lives in `src/commonMain`; the NativeKit Gradle plugin supplies the Android
launcher, window, wgpu renderer, fonts, input and lifecycle.

Use JDK 17 and Android SDK 36. Set `ANDROID_HOME`, or create an ignored
`local.properties` here containing `sdk.dir=/path/to/android-sdk`. The plugin
selects NDK `28.2.13676358`.

From the repository root:

```sh
./gradlew -p samples/hello assembleDebug
```

The debug APK is written to `build/outputs/apk/debug/` in this directory and
contains ARM64 and x86_64 native libraries. Software keyboard/IME, capture and
other unfinished system services are outside this sample's scope.

A fresh Maven-only build at this SDK version passed APK signature, native
entrypoint, runtime/font/license and 16 KiB alignment checks for both ABIs.
Physical Android device execution remains unverified.

The same common class can run in a browser using
`com.mcal.nativekit.browser`; see the [browser setup](../../README.md#browser-application).
