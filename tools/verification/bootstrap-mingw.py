#!/usr/bin/env python3
"""Install pinned Ubuntu MinGW packages to a fresh user-owned directory.

This provisions tools only; it does not compile or launch NativeKit builds.
"""
import argparse
import hashlib
import json
import os
import pathlib
import shutil
import subprocess
import tempfile
import urllib.request

BASE = 'https://archive.ubuntu.com/ubuntu/'
GCC = '13.2.0-6ubuntu1+26.1'
BIN = '2.45.90.20260125-1ubuntu1+13.3'
DEV = '13.0.0-2ubuntu1'
# Ubuntu resolute package index: name, version, architecture, pool, size, SHA256.
PACKAGES = (
 ('gcc-mingw-w64-x86-64-posix', GCC, 'amd64', 'g/gcc-mingw-w64', 35401298, '0855fa1d4a618550faac3a3e4352aa3226833b28184ad3c3b496a68a22c4eda2'),
 ('g++-mingw-w64-x86-64-posix', GCC, 'amd64', 'g/gcc-mingw-w64', 14701014, '52c3613f386e462ae71105d1a0b2a48d866ccb048ad253acff629c5a2291252d'),
 ('gcc-mingw-w64-x86-64-posix-runtime', GCC, 'amd64', 'g/gcc-mingw-w64', 14036962, 'aca6b438e0b55b11cedcf1170a1ee26e7979e34192e34f6e6389e560908a5bfc'),
 ('gcc-mingw-w64-base', GCC, 'amd64', 'g/gcc-mingw-w64', 188046, 'a30c07e807e9874ea93909448c5d6d37f9569ebe60ad32de8e490aad198538a3'),
 ('binutils-mingw-w64-x86-64', BIN, 'amd64', 'b/binutils-mingw-w64', 3097918, 'f835050ed5b7fedf8f3242610fda1eb55b5472b72624f9a88de90c610b465552'),
 ('binutils-mingw-w64-base', BIN, 'amd64', 'b/binutils-mingw-w64', 163218, 'f3dbbe4aec206d7078987c9ba3286df20a5fab4ed8c63b0f0d31969c26bdfcbf'),
 ('mingw-w64-x86-64-dev', DEV, 'all', 'm/mingw-w64', 5292150, 'da40b9e2ae89d98d44b547a9e4fd01862858edb176bade9f12ad143e7ae7efe4'),
 ('mingw-w64-common', DEV, 'all', 'm/mingw-w64', 6143818, 'da9b2cb14134ca0ef3a31302df50295a2dd6fee7aa4fd888b11c6f72f8ab939e'),
)


def archive_name(package):
    name, version, arch, *_ = package
    return f'{name}_{version}_{arch}.deb'


def verify(path, package):
    size, expected = package[-2:]
    digest = hashlib.sha256()
    count = 0
    with path.open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            count += len(chunk)
            if count > size:
                raise ValueError(f'oversized archive: {path.name}')
            digest.update(chunk)
    if count != size or digest.hexdigest() != expected:
        raise ValueError(f'archive size or SHA256 mismatch: {path.name}')


def command(*args, env=None):
    return subprocess.run(args, check=True, text=True, stdout=subprocess.PIPE,
                          stderr=subprocess.PIPE, env=env).stdout.strip()


def preflight(prefix):
    bindir = prefix / 'usr/bin'
    cc = bindir / 'x86_64-w64-mingw32-gcc-posix'
    cxx = bindir / 'x86_64-w64-mingw32-g++-posix'
    # Debian alternatives are not installed when extracting. Private symlinks let
    # build scripts that ask for the generic target tools select POSIX explicitly.
    for link, target in [('x86_64-w64-mingw32-gcc', cc.name), ('x86_64-w64-mingw32-g++', cxx.name)]:
        (bindir / link).symlink_to(target)
    env = dict(os.environ, PATH=str(bindir) + os.pathsep + os.environ.get('PATH', ''))
    env.pop('GCC_EXEC_PREFIX', None)
    env.pop('COMPILER_PATH', None)
    env.pop('LIBRARY_PATH', None)
    env.pop('CPATH', None)
    for tool in (cc, cxx, bindir / 'x86_64-w64-mingw32-ar', bindir / 'x86_64-w64-mingw32-nm', bindir / 'x86_64-w64-mingw32-objdump'):
        command(str(tool), '--version', env=env)
    located = {}
    for label, compiler, arg in [('cc1', cc, '-print-prog-name=cc1'), ('cc1plus', cxx, '-print-prog-name=cc1plus'),
                                  ('crt2.o', cc, '-print-file-name=crt2.o'), ('libstdc++.a', cxx, '-print-file-name=libstdc++.a')]:
        value = command(str(compiler), arg, env=env)
        resolved = pathlib.Path(value).resolve()
        if not resolved.is_file() or not resolved.is_relative_to(prefix.resolve()):
            raise RuntimeError(f'{label} not resolved inside private prefix: {value}')
        located[label] = str(resolved.relative_to(prefix.resolve()))
    libraries = sorted(str(path.relative_to(prefix)) for path in prefix.rglob('*.dll') if path.is_file())
    if not libraries:
        raise RuntimeError('No target runtime DLLs found in extracted packages')
    return dict(sysroot=command(str(cc), '-print-sysroot', env=env), resolved=located, targetDlls=libraries)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--prefix', type=pathlib.Path, required=True, help='Fresh absolute private toolchain directory')
    parser.add_argument('--archives', type=pathlib.Path, help='Existing directory containing all exact .deb files; otherwise download')
    args = parser.parse_args()
    prefix = args.prefix
    if not prefix.is_absolute() or prefix.exists() or prefix.is_symlink():
        parser.error('--prefix must be an absolute, nonexistent path')
    prefix.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='.mingw-bootstrap-', dir=prefix.parent) as temp:
        root = pathlib.Path(temp)
        unpack = root / 'toolchain'
        unpack.mkdir()
        for package in PACKAGES:
            name, version, arch, pool, *_ = package
            filename = archive_name(package)
            archive = (args.archives / filename) if args.archives else root / filename
            if not args.archives:
                with urllib.request.urlopen(BASE + 'pool/universe/' + pool + '/' + filename, timeout=60) as source, archive.open('xb') as dest:
                    remaining = package[-2]
                    while True:
                        chunk = source.read(min(1024 * 1024, remaining + 1))
                        if not chunk:
                            break
                        if len(chunk) > remaining:
                            raise ValueError(f'oversized download: {filename}')
                        dest.write(chunk)
                        remaining -= len(chunk)
            verify(archive, package)
            for field, expected in [('Package', name), ('Version', version), ('Architecture', arch)]:
                if command('dpkg-deb', '-f', str(archive), field) != expected:
                    raise ValueError(f'archive metadata mismatch: {filename} {field}')
            command('dpkg-deb', '-x', str(archive), str(unpack))
        # GCC resolves relative to its executable, so validate again at final path.
        os.rename(unpack, prefix)
        try:
            details = preflight(prefix)
        except BaseException:
            shutil.rmtree(prefix)
            raise
        print(json.dumps(dict(prefix=str(prefix), packages=[dict(name=p[0], version=p[1], sha256=p[-1]) for p in PACKAGES], **details), indent=2))


if __name__ == '__main__':
    main()
