# Optional native WebView helper artifacts

These tasks build SDK source into real target shared libraries. Nothing downloads a compiler,
WebView2, NDK, GTK, WebKit, or prebuilt binary. Missing prerequisites fail the requested task;
they do not skip it successfully. KLIB compilation, common tests and ordinary module consumers
do not depend on these CMake tasks. Apple uses WKWebView and Wasm uses the browser adapter;
neither has a helper ZIP.

## Tasks and coordinates

| Target | Build task | Package task | ZIP native entry |
| --- | --- | --- | --- |
| androidNativeArm64 | buildWebViewHelperAndroidNativeArm64 | packageWebViewHelperAndroidNativeArm64 | lib/libnativekit_webview.so |
| androidNativeX64 | buildWebViewHelperAndroidNativeX64 | packageWebViewHelperAndroidNativeX64 | lib/libnativekit_webview.so |
| linuxX64 | buildWebViewHelperLinuxX64 | packageWebViewHelperLinuxX64 | lib/libnativekit_webview.so |
| linuxArm64 | buildWebViewHelperLinuxArm64 | packageWebViewHelperLinuxArm64 | lib/libnativekit_webview.so |
| mingwX64 | buildWebViewHelperMingwX64 | packageWebViewHelperMingwX64 | lib/nativekit_webview.dll |

Tasks are scoped under `:webview:`. Each `validateWebViewHelper<Target>Archive` depends on its
package task and repeats archive validation. Package tasks depend on the target build unless an
explicit local archive is supplied. Explicit configure/compile/install Exec tasks invoke CMake only when requested. CMake builds Release
with two jobs by default, installs into
`build/webview-helper/<target>/stage`, and writes completion metadata only after binary inspection.
It does not build the optional display integration executables.

Artifacts are `com.github.timscriptov.nativekit:runtime-webview-<targetlowercase>:<sdkVersion>@zip`,
using the project's group and version. For example:
`com.github.timscriptov.nativekit:runtime-webview-linuxarm64:0.1.0-SNAPSHOT@zip`.
The project registers one Maven publication per target, with an artifact produced by its validation
task. Merely configuring the project does not build or publish anything. No publication has been run.
Root owns application plugin resolution, staging, remote artifact SHA pins and release publication.

## Installed build inputs

All paths below are local Gradle properties. `<target>` uses the exact camel-case target in the table.

| Property | Meaning |
| --- | --- |
| nativekit.webview.cmake | Installed CMake >=3.20 executable, default cmake |
| nativekit.webview.generator | Installed CMake generator, default Ninja |
| nativekit.webview.parallel | Explicit native build parallelism, default 2, range 1..32 |
| nativekit.webview.<target>.toolchain | CMake toolchain file for the real target compiler |
| nativekit.webview.<target>.sysroot | Installed target sysroot |
| nativekit.webview.<target>.pkgConfigLibdir | Target pkg-config directories, separated by the build host path separator |
| nativekit.webview.ndk | Installed Android NDK r27+ root; ANDROID_NDK_HOME is the fallback |
| nativekit.webview.androidApi | Android minimum API, default 26, minimum 26 |
| nativekit.webview.webview2Include | Official SDK directory containing WebView2.h |
| nativekit.webview.webview2Loader | Official WebView2Loader static/import library compatible with the selected toolchain |
| nativekit.webview.webview2License | Official WebView2 SDK redistributable license/notice text |
| nativekit.webview.<target>.archive | Explicit local archive override; fully validated against target, SDK version and current source before use |

A native Linux build uses the installed host C++ compiler, pkg-config, GTK >=3.24.25,
WebKitGTK 4.1 API >=2.40, and wayland-client development packages. A cross Linux build requires
all three target toolchain/sysroot/pkgConfigLibdir properties. The Gradle/Kotlin build logic clears PKG_CONFIG_PATH
and sets PKG_CONFIG_SYSROOT_DIR/PKG_CONFIG_LIBDIR so cross builds do not consume host `.pc` files.
The compiler and linker still have to resolve actual target headers/libraries; empty sysroots fail.

Android uses the NDK's android.toolchain.cmake, arm64-v8a or x86_64 ABI, c++_shared, and flexible
page sizes. CMake also sets maximum/common page size to 16384. The artifact inspector checks every
ELF PT_LOAD alignment and offset/address congruence, and rejects Android load segments below 16 KiB.
Compression in this distribution ZIP does not change ELF alignment. Root's APK packaging must still
stage the target library in the correct ABI directory and perform the APK's 16 KiB zip alignment.
The Java NativeKitWebView host and a matching libc++_shared.so must be packaged independently by root.
The helper archive includes Java source as provenance, not compiled Java classes or a C++ runtime.

Windows requires an explicit Clang-MinGW toolchain, official WebView2 SDK headers, compatible loader
library and the supplied vendor license. Cross Windows builds also require an actual MinGW sysroot.
The CMake target uses Clang MS extensions for official COM UUID attributes, portable COM wrappers,
ole32/user32/uuid, and the exact nativekit_webview.dll name. No WRL/ATL dependency is introduced.
A Microsoft-only static `.lib` is not a compatible MinGW input; provide a real compatible library
or a toolchain-compatible import library for the official loader DLL. This task does not fetch or
redistribute the WebView2 Runtime. Fresh Windows link and STA/runtime checks remain required.

## Archive contract

The Gradle Zip task uses reproducible file order, normalized timestamps, 0644 files and 0755
directories, includes no empty directories, and writes deterministic JSON. Byte reproducibility
assumes the same Gradle/JDK implementation and identical input bytes. A local archive override
is validated and re-emitted from checked payload bytes using this policy into `build/distributions/`.
The producer is module-owned Kotlin in `native/artifacts.gradle.kts`; it uses installed CMake and
Gradle archive tooling, with no public Python generator or additional packaging runtime.

- `lib/<helper>` is the only bundled native binary.
- `metadata/abi.json` records WebView ABI 1, GTK host ABI 1 on Linux, 64-bit pointers and required exports.
- `metadata/exports.txt` is the exact target C ABI export list.
- `metadata/source/` carries the target helper/header/CMake/recipe sources and origin notice.
- `metadata/build-info.json` binds source SHA-256 values to the inspected library SHA-256; it records
  target dependency imports, architecture and Android load alignment, NDK revision/minimum API, and
  the explicit toolchain or WebView2 header/loader/license hashes where applicable.
- `metadata/manifest.json` binds SDK version, artifactId, target, ABI, external requirements and every
  other entry's SHA-256/size. It never includes a host-specific absolute build path or timestamp.
- `notices/` includes the NativeKit MIT license/origin, an external dependency inventory, and the
  supplied official WebView2 SDK notice for Windows, including when its loader was statically linked.

The validator parses ELF64/PE32+ without loading/executing target code. It rejects wrong architecture,
missing/undefined ABI function exports, forwarded Windows ABI exports, malformed binary structures,
stale source/header/export metadata, wrong SDK version/target, mutated library/notices, oversized
archives and unsafe/duplicate payload entries. The metadata is provenance, not a cryptographic proof
that an arbitrary binary was compiled from claimed source: root must apply trusted release SHA pins.
Runtime version probes and real engine/lifecycle tests remain separate gates.

GTK/WebKit/Wayland, WebView2 Runtime, optional WebView2Loader.dll, OS system DLLs, and target C++
shared runtimes are external dependencies. None are silently copied into the ZIP. Actual ELF
DT_NEEDED/PE import names are recorded so root can stage SDK-owned redistributable dependencies or
verify OS prerequisites and their licenses. Static WebView2 loader code, if selected by packaging,
is part of the helper and covered by the supplied vendor notice. Engine/runtime redistribution
must be reviewed independently when root elects to bundle any such file.

## Source fixture gates

`:webview:checkWebViewArtifactInputFixtures` creates synthetic ELF/PE byte and ZIP inputs in its
private temporary directory; those bytes are never runnable backends. It covers target
architecture/export ownership, forwarded DLL exports, Android 16 KiB rejection, deterministic
fixture output, source drift, SDK version, notice tampering and malformed inputs.
`native/tests/check_dynamic_loading_source.py` remains the accepted source-only lazy-linking
checker; it generates no SDK artifact. The production artifact pipeline contains no Python.
No fixture task, script, build or test has been executed in this source lane. Root must run the gates and
perform actual target helper builds, fresh absent-helper SDL/GTK fallback checks, Android APK
alignment inspection, Linux X11/Wayland rendering/input/IME, and Windows WebView2 runtime gates.
