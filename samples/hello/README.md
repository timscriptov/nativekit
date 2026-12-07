# Hello NativeKit

A standalone application using the published `0.1.0-alpha.19` SDK. Application
code lives in `src/commonMain`; the NativeKit Gradle plugin supplies the Android
launcher, window, wgpu renderer, fonts, input, system text editor, clipboard and
lifecycle. The common screen includes ordinary, multiline and password fields.

Use JDK 17 and Android SDK 36. Set `ANDROID_HOME`, or create an ignored
`local.properties` here containing `sdk.dir=/path/to/android-sdk`. The plugin
selects NDK `28.2.13676358`.

From the repository root:

```sh
./gradlew -p samples/hello assembleDebug
```

The debug APK is written to `build/outputs/apk/debug/` in this directory and
contains ARM64 and x86_64 native libraries. Capture and other unfinished system
services are outside this sample's scope.

A fresh public Maven build at SDK `0.1.0-alpha.11` passed APK signature, native
entrypoint, runtime/font/license and 16 KiB alignment checks for both ABIs.
Its R8 build retained all fourteen JNI methods with matching descriptors.
Physical Android device execution remains unverified.

The same common class can run in a browser using
`com.mcal.nativekit.browser`; see the [browser setup](../../README.md#browser-application).
