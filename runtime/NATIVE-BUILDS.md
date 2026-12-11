# Building the combined runtime from source

Each of `linuxX64`, `linuxArm64`, `androidNativeArm64`, `androidNativeX64`,
`mingwX64`, `macosArm64`, `macosX64`, `iosArm64` and `iosSimulatorArm64` has
`build<Target>Runtime`, `validate<Target>Runtime` and `package<Target>Runtime`
tasks in `:runtime` (capitalize the first target letter). For example:

```sh
./gradlew :runtime:packageLinuxX64Runtime
```

The build requires the installed Rust 1.93.1 toolchain, installed target and all
locked crate sources. It invokes Cargo with `--locked --offline`, release mode
and one job; it never downloads an old binary or installs tools. Set
`nativekit.runtimeCargoTargetDir` to reuse a dedicated Cargo target directory.
Cross-toolchains, sysroots and target dependencies must already be installed.
The Linux arm64 and Windows defaults are respectively `aarch64-linux-gnu-gcc`
and `x86_64-w64-mingw32-gcc`; override with
`-Pnativekit.runtime.<target>.linker=/absolute/compiler` when necessary.
Android needs `ANDROID_NDK_HOME`, an installed API 26 NDK compiler and the
matching C++ toolchain. Apple targets require macOS, Xcode and the appropriate
SDK; deployment targets are iOS 13 and macOS 11. Missing prerequisites fail.

Validation inspects architecture and the two public root exports, compares all
six new module export manifests with the source lookup table, and records native
dependencies. Android additionally checks every ELF load segment for 16 KiB
alignment. This inspection is not execution or a substitute for ABI/device tests.
The optional `nativekit.runtime.readelf`, `nativekit.runtime.nm` and
`nativekit.runtime.objdump` properties select installed cross-inspection tools.

The ZIP contains libraries under `lib/`: a `.so` on Linux/Android, a DLL on
Windows, an `.a` on iOS, and both `.a` and `.dylib` on macOS. Apple static
consumers must force-load the archive and retain/export `nk_runtime_lookup` and
`nk_runtime_abi_version`. The macOS dylib has the install name
`@rpath/libnativekit_runtime.dylib`. If Android needs the NDK's shared libc++, the
archive also contains the matching aligned `libc++_shared.so` and NDK notice;
the Android consumer must stage exactly one matching copy for each ABI.

Packaging includes the locked dependency metadata, compiled dependency license
evidence, Rust standard library notices, SDK license, lookup manifests, hashes,
source inventory and build/inspection provenance. Missing notices fail the
package rather than being invented. A successful library build is therefore not
permission to distribute it: outstanding dependency attribution gaps must be
resolved before packaging. The source-built archive is selected for existing
runtime Maven publications only with `-Pnativekit.buildRuntimeFromSource=true`;
normal configuration and unrelated KLIB compilation remain lazy. Release owners
must build and validate on each target, review notices, publish and pin the actual
archive digest before downstream consumers can use it. No build, test, signing,
target execution or publication is claimed by this recipe alone.

For `mingwX64`, the producer resolves the configured linker without a shell and
uses its executable name and directory to find the matching C++ compiler and
archiver. GNU `gcc`, `gcc-posix`, `gcc-win32`, and version-suffixed drivers use
the corresponding `g++` variant and matching `ar` (with the same target prefix,
if present); Clang drivers use the
matching `clang++` and sibling `llvm-ar`. Private symlink invocation paths are
preserved, including target-prefixed Clang driver names. Missing siblings fail
before Cargo starts. Set `-Pnativekit.runtime.mingwX64.cxx=/absolute/cxx` and/or
`-Pnativekit.runtime.mingwX64.ar=/absolute/ar` for a nonstandard toolchain; a
nonstandard linker name requires both overrides. PATH names and `.exe` tools
are supported. The compiler targets must match and identify Windows GNU x86-64.
The producer records each tool's invocation/canonical paths, SHA256, version,
and compiler target in `build.json`, and verifies the hashes again after Cargo.
These checks do not prove that independently supplied tool binaries or their
runtime libraries are compatible. Windows runtime DLL packaging remains a
separate dependency-closure validation task.

Windows packaging inspects the fresh Root and each non-system import as x64
PE32+ DLLs, recursively to a bounded depth and count. Normal imports are
recorded in `licenses/validation.json`; nonzero delay-import directories fail
closed. Windows system DLLs and API-set contracts use an explicit baseline;
unknown non-system names fail rather than being copied from PATH. Supported GNU
runtime imports are resolved by the exact build CC/CXX `-print-file-name`,
inside the matching toolchain prefixes, and re-inspected and hashed before stage.
The resulting closure is staged alongside Root and included in the package file
hash inventory. This does not establish execution on Windows; new legitimate
system or toolchain imports may need an evidence-based baseline update.

When the validated closure is nonempty, set
`-Pnativekit.runtime.mingwX64.runtimeNotices=/absolute/private/notice-dir`.
The directory must contain complete actual upstream license texts, runtime
exception texts and attribution documents for the matching toolchain, together
with `provenance.json` in this form (hashes are lowercase SHA256):

```json
{
  "ccSha256": "<build cc hash>", "cxxSha256": "<build cxx hash>",
  "upstreamUrl": "https://example.invalid/toolchain-release",
  "packageVersion": "<verified toolchain version>",
  "dlls": {"libstdc++-6.dll": "<actual DLL hash>"},
  "files": {"LICENSE.txt": "<license hash>", "EXCEPTION.txt": "<exception hash>", "COPYRIGHT.txt": "<attribution hash>"},
  "licenseFiles": ["LICENSE.txt"], "runtimeExceptionFiles": ["EXCEPTION.txt"],
  "attributionFiles": ["COPYRIGHT.txt"]
}
```

Include every DLL in the actual closure in `dlls`, and identify all required
full texts and notices under safe relative paths. These fields bind supplied
attribution evidence to the exact binary hashes; a copyright summary alone is
not a full license. Obtain the documents and their source provenance from the
specific verified toolchain distribution. Missing evidence is a packaging error;
there is no requirement to provide this directory for an empty closure.

`:runtime:verifyMingwPeParserFixtures` exercises synthetic parser and notice
security fixtures; it does not compile or execute a Windows binary.

The Windows system-import baseline is explicit. The first fresh GNU x64 build
also imports `BCryptPrimitives.dll`, `D3D11.dll`, `Mmdevapi.dll`, `Opengl32.dll`,
`UIAutomationCore.dll` and `api-ms-win-core-winrt-error-l1-1-0.dll`; these are OS
components/contracts, not toolchain DLLs to copy. The WinRT error API-set contract
requires Windows 10 1709 (10.0.16299) or later for this import mapping. That is a
loader baseline, not proof of graphics, audio or accessibility execution on that OS.
Unknown system/API-set names still fail validation. Classification references:

- [ProcessPrng / BCryptPrimitives](https://learn.microsoft.com/en-us/windows/win32/seccng/processprng)
- [D3D11CreateDevice](https://learn.microsoft.com/en-us/windows/win32/api/d3d11/nf-d3d11-d3d11createdevice)
- [ActivateAudioInterfaceAsync / Mmdevapi](https://learn.microsoft.com/en-us/windows/win32/api/mmdeviceapi/nf-mmdeviceapi-activateaudiointerfaceasync)
- [wglCreateContext / Opengl32](https://learn.microsoft.com/en-us/windows/win32/api/wingdi/nf-wingdi-wglcreatecontext)
- [UiaRaiseAutomationEvent](https://learn.microsoft.com/en-us/windows/win32/api/uiautomationcoreapi/nf-uiautomationcoreapi-uiaraiseautomationevent)
- [Windows API-set contracts](https://learn.microsoft.com/en-us/uwp/win32-and-com/win32-apis)
