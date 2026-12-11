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
