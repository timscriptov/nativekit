# Private MinGW POSIX bootstrap

`bootstrap-mingw.py` provisions only the x86-64 Windows GNU cross toolchain;
it does not run Cargo, Gradle, or a compiler build. It requires a Linux amd64
host, Python 3, `dpkg-deb`, and the host dynamic libraries required by Ubuntu
resolute's GCC/binutils packages (libc >= 2.38, GMP, ISL, MPC, MPFR, zstd,
zlib, libgcc and libstdc++). The eight package versions, archive byte sizes and
SHA256 values are pinned in the script from the Ubuntu resolute apt package
index. The canonical source is `https://archive.ubuntu.com/ubuntu/` and each
archive's package, architecture and version are also checked via `dpkg-deb -f`.
No sudo, dpkg database updates, package scripts, or global alternatives are used.

From the SDK checkout, root may run this once network access and disk budget are
available (roughly 79 MB download plus 483 MiB extracted; allow staging space):

```sh
/home/desktop/.local/bin/nativekit-task python3 tools/verification/bootstrap-mingw.py \
  --prefix /home/desktop/.cache/nativekit-tools/mingw-posix-resolute
```

The destination must not exist. To use independently obtained identical
archives without network access, add `--archives /absolute/directory`.
Extraction occurs in a private temporary directory; SHA/metadata failure leaves
no destination. Private `gcc` and `g++` aliases select the POSIX variants.
The final-path preflight checks executable loading and verifies that `cc1`,
`cc1plus`, `crt2.o`, and `libstdc++.a` resolve inside the private prefix; it
reports sysroot and target DLL paths as JSON. It does not claim that relocation
or cross-compilation works if preflight fails. Do not mix package versions or
reuse an existing destination as an implicit cache.

For the later Windows Root cross-build, prepend this private `usr/bin` to PATH,
set the SDK runtime linker property to its `x86_64-w64-mingw32-gcc-posix`, and
forward `CXX_x86_64_pc_windows_gnu` and `AR_x86_64_pc_windows_gnu` to the
matching private `g++-posix` and `ar`. Use the canonical nativekit-kmp skill's
`scripts/build.py` runner, including explicit `--env` forwarding as needed;
this bootstrap is not a build runner. Validate the final PE with the private
`objdump -p` and inventory its actual DLL imports. The package DLL inventory
alone does not establish which DLLs the Root requires; any non-system runtime
DLL must be staged and licensed or the build configured to link it statically.
Cross-compilation does not establish execution on Windows.
