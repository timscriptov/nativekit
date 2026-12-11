# GTK/WebKit Linux host prerequisites

`gtk-webkit-ubuntu-resolute-amd64.json` records the current authenticated Ubuntu
26.04 apt candidate metadata for `libgtk-3-dev`, `libwebkit2gtk-4.1-dev`,
`libjavascriptcoregtk-4.1-dev` and the existing `libwayland-dev`: 59 new
packages, zero upgrades, 52,806,070 archive bytes and 219,067 KiB installed.
It is a host-specific snapshot, not an instruction to install packages or a
claim that the UI gate has passed. Each entry records version, architecture,
official archive path, byte count, SHA256 and dependency metadata. Apt indices
and system packages can change; rerun the simulation and review new pins rather
than silently substituting versions.

For an optional private **compile-only** sysroot, root may run:

```sh
/home/desktop/.local/bin/nativekit-task python3 tools/verification/gtk-webkit-prerequisites.py \
  prepare-private --prefix /home/desktop/.cache/nativekit-tools/gtk-webkit-resolute
```

`--archives /absolute/dir` uses already downloaded matching `.deb` files. The
script validates a read-only apt simulation against all pins, then validates
archive size/SHA256 and dpkg metadata before extraction into a fresh private
prefix. It rewrites only the prefix's pkg-config paths and prints
`PKG_CONFIG_PATH`, `LD_LIBRARY_PATH` and flags for a later compile experiment;
normal installed dependency paths still come from the host. This mode does not
establish that subprocess paths, sandboxing, loader closure or the GUI work and
must not be used as evidence of a WebView runtime pass. In particular, upstream
WebKit's process-path code restricts `WEBKIT_EXEC_PATH` to developer builds;
Ubuntu's exact package still needs separate verification. No global installation,
sudo, package scripts or alternatives are run by the script.

For the actual system-host gate, first install the reviewed distribution
prerequisites through the host's normal package manager under the owner's
control. Then, with the real X11 session and clean loader/pkg-config environment:

```sh
DISPLAY=:10 /home/desktop/.local/bin/nativekit-task python3 tools/verification/gtk-webkit-prerequisites.py verify-installed
```

The verifier checks exact package versions, system pkg-config modules, loader
entries, installed WebKit subprocess helpers and `DISPLAY`; it does not render a
page or test X11 reachability. It reports `prerequisites-verified`, never a gate
pass. No Wayland session was present in the source audit; X11 success is not
Wayland evidence.

Use the canonical nativekit-kmp `scripts/build.py` resource-controlled runner for
the actual host steps: configure `webview/native` with
`-DNATIVEKIT_WEBVIEW_TESTS=ON`, build with one job, then run CTest against that
fresh build directory with `--output-on-failure --output-junit /absolute/new.xml`.
Capture the UNIX start time before CTest and its actual exit code. Finally run:

```sh
/home/desktop/.local/bin/nativekit-task python3 tools/verification/gtk-webkit-prerequisites.py \
  check-report --junit /absolute/new.xml --ctest-exit ACTUAL_EXIT_CODE --started GATE_START_UNIX_TIME
```

The report check rejects a stale/missing report, nonzero CTest exit, absent or
duplicate required cases, and failed or skipped cases (including CTest's skip
code 77). The two required cases are `webview_gtk_integration` and
`gtk_host_integration`. The normal WebKit sandbox must remain enabled; failures
from missing helpers, sandbox, display or driver support are gate failures, not
successful skips. Kotlin NativeKit GTK/window embedding and Wayland remain
separate runtime gates.

## Reviewed system installation

`install-gtk-webkit.py --plan` is read-only and prints the full pinned package
list and disk forecast. After reviewing it, an authorized administrator may run
`--install` once. The installer does not add repositories, upgrade or remove
packages; it takes the existing NativeKit build lock, checks the user manager for
active NativeKit services, and places itself and inherited APT children in a
fresh leaf under the existing aggregate cgroup. It verifies the parent CPU and
RAM limits, limits affinity to CPUs 0 and 1, restores its original cgroup and
affinity, and removes the empty leaf. If these checks fail, no APT operation is
started. A changed apt plan, any upgrade/removal, wrong package hash, insufficient
space for archives plus installed size plus 2 GiB, or missing post-install
prerequisite is a failure. Packages are downloaded into a temporary root-owned
folder and validated against the pinned archive hashes and dpkg metadata. APT
`--print-uris` supplies its exact cache filenames, including encoded epochs; the
installer validates each URI/size against the pinned set and fills a private APT
archive cache. Both the local-file simulation and a version-pinned cache-backed
simulation must match the reviewed plan before `--no-download` installation. The script
does not run or report the CTest gate.

```sh
/home/desktop/.local/bin/nativekit-task python3 tools/verification/install-gtk-webkit.py --plan
sudo python3 /absolute/sdk/tools/verification/install-gtk-webkit.py --install
```

Only when explicitly requested, `--install --clean-apt-cache` removes root-owned
regular `*.deb` files directly under `/var/cache/apt/archives` before downloading;
it does not remove package lists, system packages, other directories, or symlink
targets. This is separate from application installation and is never implicit.
The installer verifies installed versions and system helpers afterward without
requiring DISPLAY; the real X11 verifier and CTest gate remain separate.

## X11-hosted Wayland C ABI gate

`run-gtk-webkit-wayland.py` is a test runner for an already freshly built
`webview/native` CMake directory; it does not compile or download anything.
Ubuntu's `weston 14.0.2-5` is required. The runner must itself be launched as
user 1000 through the canonical `nativekit-kmp/scripts/build.py` runner: it
checks that the common build lock is held, that the process is in the aggregate
NativeKit cgroup, and that its CPU affinity is 0,1. It starts only an owned
Weston X11 backend with the pixman renderer, a private mode-0700
`XDG_RUNTIME_DIR` and a private Unix socket. Only Weston receives the explicit
local Unix parent `DISPLAY`; tests and WebKit have `DISPLAY` removed and use
`GDK_BACKEND=wayland`. It leaves the normal WebKit sandbox enabled, and fails if
the compositor dies or the two real C ABI tests fail or skip. The compositor
and test process groups are terminated and joined, including on failure;
bounded logs, CTest JUnit, and a new JSON result remain beside the report path.
This is real Wayland-client evidence on X11-hosted software Weston, not
physical DRM, GPU, physical input-device, or Kotlin NativeKit application-host validation.

Before the fresh build, record its UNIX start timestamp and create a JSON object
whose keys are the seven repository-relative paths in the runner's `SOURCES`
constant and whose values are each file's lowercase SHA256. Use the canonical
runner to configure `webview/native` with `-DNATIVEKIT_WEBVIEW_TESTS=ON` and
build the helper and both C ABI tests. Record the SHA256 of the resulting
`libnativekit_webview.so`, `webview_gtk_integration`, and
`gtk_host_integration`, and of `/usr/bin/weston`. Then execute, substituting
absolute paths, those hashes, and the original build start timestamp:

```sh
/home/desktop/.local/bin/nativekit-task python3 /home/desktop/.codex/skills/nativekit-kmp/scripts/build.py \
  --repo /absolute/sdk --label gtk-wayland -- \
  python3 /absolute/sdk/tools/verification/run-gtk-webkit-wayland.py \
  --source-root /absolute/sdk --source-manifest /absolute/new-source-hashes.json \
  --build-dir /absolute/fresh-cmake-build --built-not-before BUILD_START_UNIX_TIME \
  --helper-sha256 HELPER_SHA256 --webview-test-sha256 WEBVIEW_TEST_SHA256 \
  --gtk-test-sha256 GTK_HOST_TEST_SHA256 --weston /usr/bin/weston \
  --weston-sha256 WESTON_SHA256 --parent-display :10 --report /absolute/new-wayland-report.json
```

The runner checks the source inventory again after testing, verifies the CMake
source/test configuration and fresh binary timestamps/hashes, and uses `ldd`
to require that both test executables resolve the selected helper. Hashes and
timestamps establish the selected inputs and freshness, not by themselves a
cryptographic proof of the compiler invocation; retain the canonical build
receipt as that separate evidence. Report paths must not already exist. The
separate pure test `test_run_gtk_webkit_wayland.py` uses synthetic files only.

To additionally run the public Kotlin GTK host gate under the **same** Weston,
add all three arguments to the command above:

```text
--kotlin-script /absolute/reviewed-gtk-wayland-gate.sh
--kotlin-sha256 REVIEWED_SCRIPT_SHA256
--kotlin-xml-dir /absolute/path/to/platform/test-results/linuxX64Test
```

The reviewed script is run once with `/bin/bash` and the SDK root as its working
directory after both C ABI tests pass. It must invoke the SDK's own
`:platform:verifyLinuxGtkHostRuntime` gate with `--no-daemon`,
`-PlinuxGtkHostTests=true`, `-PlinuxGtkHostTestBackend=wayland`, and the
separately pinned fresh Root/helper inputs. It inherits the private `XDG_RUNTIME_DIR`/`WAYLAND_DISPLAY`, receives
`GDK_BACKEND=wayland`, and has no `DISPLAY`; no second Weston is started. The
script hash is checked before and after the payload. Its output is captured in
a separate bounded `.kotlin.log` and the payload has a 600-second deadline.
The runner deletes only old `TEST-*.xml` files in the explicitly supplied,
validated platform results directory before the payload, then requires a zero
exit and fresh XML containing both required GTK host cases without any failed
or skipped testcase. The JSON result includes `kotlinTests` only after that
check; an error or missing report remains a failed gate. The `.sh` payload and
its hash are controlled by the caller; this runner does not invent Gradle flags
or replace the platform gate's own checks.
