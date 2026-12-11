# macOS SDL runtime artifact

`:runtime:macSdlRuntimeZip` builds the SDL shared library on macOS using Xcode,
the macOS SDK, CMake and the official SDL 2.32.10 source release. It does not
use the upstream binary DMG. The [official release asset metadata](https://github.com/libsdl-org/SDL/releases/expanded_assets/release-2.32.10)
identifies `SDL2-2.32.10.tar.gz` and SHA-256
`5f5993c530f084535c65a6879e9b26ad441169b3e25d789d83287040a9ca5165`;
the download and build both check that digest. The source pin is distinct from
any future SDK binary artifact pin.

The recipe requests a universal arm64 and x86_64 dylib targeting macOS 11.0,
rewrites its install name to `@rpath/libSDL2.dylib`, applies an ad hoc signature,
and verifies the signature, both slices,
deployment versions, install names and system-only dependencies with Xcode tools.
That install name matches the bundled filename, so no additional versioned
soname or symlink is required. The ZIP contains `lib/libSDL2.dylib`, upstream
`LICENSE.txt`, `runtime.properties`, and `licenses/build-manifest.json` with
toolchain, dependency and source/binary hash information. ZIP entry ordering and
timestamps are normalized; binary reproducibility across Xcode versions is not
claimed. Generated apps need a suitable Frameworks rpath and may require bundle
signing after staging.

The optional Maven publication is
`com.github.timscriptov.nativekit:runtime-sdl2-macos:<sdkVersion>@zip`.
The publication is registered only with `-Pnativekit.publishMacSdl=true`;
normal KLIB configuration and unrelated publications do not build it. Explicit building or publication
requires macOS and the listed tools and fails on other hosts. After an actual
host build and artifact review, the release owner must publish the ZIP and record
its real checksum in the launcher's `sdlMacOS.sha256` pin; `sdlMacOS.release`
and `sdlMacOS.asset` can identify the release and asset when the release pipeline
uses them. No binary digest or publication is asserted by this source recipe.
The launcher supports a paired local archive and hash override during validation.

No macOS build, Mach-O inspection, app launch, or signing validation has yet been
performed for this recipe. Those checks must run on the appropriate Apple host.
