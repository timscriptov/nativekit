#!/usr/bin/env python3
"""Pinned Ubuntu GTK/WebKit prerequisites; private mode is compile-only."""
import argparse
import hashlib
import json
import os
import pathlib
import re
import shutil
import subprocess
import tempfile
import urllib.request
import xml.etree.ElementTree as ET

MANIFEST = pathlib.Path(__file__).with_name('gtk-webkit-ubuntu-resolute-amd64.json')
MODULES = ['gtk+-3.0', 'webkit2gtk-4.1', 'javascriptcoregtk-4.1', 'wayland-client']
TESTS = {'webview_gtk_integration', 'gtk_host_integration'}


def run(*args, env=None):
    return subprocess.run(args, check=True, text=True, stdout=subprocess.PIPE,
                          stderr=subprocess.PIPE, env=env).stdout.strip()


def digest(path):
    h = hashlib.sha256()
    with path.open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            h.update(chunk)
    return h.hexdigest()


def pins():
    value = json.loads(MANIFEST.read_text())
    if value['formatVersion'] != 1 or value['baseUrl'] != 'https://archive.ubuntu.com/ubuntu/':
        raise RuntimeError('Invalid prerequisite manifest')
    packages = value['packages']
    if len(packages) != 59 or len({p['name'] for p in packages}) != len(packages):
        raise RuntimeError('Invalid prerequisite inventory')
    for p in packages:
        if (p['architecture'] not in ('amd64', 'all') or not re.fullmatch(r'[0-9a-f]{64}', p['sha256']) or
            p['size'] <= 0 or not p['filename'].startswith('pool/') or '..' in p['filename'].split('/')):
            raise RuntimeError('Invalid prerequisite package pin')
    return value


def host_identity():
    if run('dpkg', '--print-architecture') != 'amd64':
        raise RuntimeError('Pinned prerequisite set requires Ubuntu amd64')
    values = pathlib.Path('/etc/os-release').read_text()
    if not re.search(r'^ID=ubuntu$', values, re.M) or not re.search(r'^VERSION_CODENAME=resolute$', values, re.M):
        raise RuntimeError('Pinned prerequisite set requires Ubuntu resolute')


def check_baseline(manifest):
    # apt simulation reads system state but never changes the package database.
    output = run('apt-get', '-s', '--no-install-recommends', 'install', *manifest['requested'], env=dict(os.environ, LC_ALL='C'))
    if not re.search(r'^0 upgraded, 59 newly installed, 0 to remove', output, re.M):
        raise RuntimeError('Host dependency baseline changed; regenerate and review the pinned set')
    plan = {(m.group(1), m.group(2)) for line in output.splitlines()
            if (m := re.match(r'^Inst (\S+) \((\S+)', line))}
    expected = {(p['name'], p['version']) for p in manifest['packages']}
    if plan != expected:
        raise RuntimeError('APT candidate versions differ from the committed prerequisite pins')


def verify_archive(archive, package):
    if archive.stat().st_size != package['size'] or digest(archive) != package['sha256']:
        raise RuntimeError('Archive size/hash mismatch: ' + package['name'])
    for field, key in [('Package', 'name'), ('Version', 'version'), ('Architecture', 'architecture')]:
        if run('dpkg-deb', '-f', str(archive), field) != package[key]:
            raise RuntimeError('Archive metadata mismatch: ' + package['name'])


def private_env(prefix):
    env = dict(os.environ)
    pcdirs = [prefix / 'usr/lib/x86_64-linux-gnu/pkgconfig', prefix / 'usr/lib/pkgconfig', prefix / 'usr/share/pkgconfig']
    env['PKG_CONFIG_PATH'] = os.pathsep.join(str(p) for p in pcdirs if p.is_dir())
    env.pop('PKG_CONFIG_SYSROOT_DIR', None)
    env.pop('PKG_CONFIG_LIBDIR', None)
    libs = [prefix / 'usr/lib/x86_64-linux-gnu', prefix / 'usr/lib']
    env['LD_LIBRARY_PATH'] = os.pathsep.join(str(p) for p in libs if p.is_dir())
    return env


def prepare_private(prefix, archives):
    manifest = pins(); host_identity(); check_baseline(manifest)
    if archives is not None and (not archives.is_absolute() or not archives.is_dir()):
        raise RuntimeError('Archive directory must be absolute and available')
    if not prefix.is_absolute() or prefix.exists() or prefix.is_symlink():
        raise RuntimeError('Private prefix must be an absolute, nonexistent path')
    prefix.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='.gtk-webkit-', dir=prefix.parent) as temp:
        scratch = pathlib.Path(temp); extracted = scratch / 'root'; extracted.mkdir()
        for package in manifest['packages']:
            archive = archives / pathlib.Path(package['filename']).name if archives else scratch / pathlib.Path(package['filename']).name
            if archives is None:
                url = manifest['baseUrl'] + package['filename']
                with urllib.request.urlopen(url, timeout=90) as source, archive.open('xb') as dest:
                    remaining = package['size']
                    while True:
                        chunk = source.read(min(1024 * 1024, remaining + 1))
                        if not chunk: break
                        if len(chunk) > remaining: raise RuntimeError('Oversized package download')
                        dest.write(chunk); remaining -= len(chunk)
            verify_archive(archive, package)
            run('dpkg-deb', '-x', str(archive), str(extracted))
        os.rename(extracted, prefix)
        try:
            # Rewrite only private pkg-config metadata; installed system .pc files
            # keep their original /usr paths. This is not a runtime relocation.
            for path in prefix.rglob('*.pc'):
                if path.is_symlink() or not path.is_file(): continue
                if not path.resolve().is_relative_to(prefix.resolve()): raise RuntimeError('Escaping pkg-config path')
                original = path.read_text()
                fixed = re.sub(r'(?<![A-Za-z0-9_./-])/usr(?=/|$)', str(prefix / 'usr'), original, flags=re.M)
                path.write_text(fixed)
            env = private_env(prefix)
            run('pkg-config', '--exists', *MODULES, env=env)
            for name in MODULES[:3]:
                pcdir = pathlib.Path(run('pkg-config', '--variable=pcfiledir', name, env=env)).resolve()
                if not pcdir.is_relative_to(prefix.resolve()):
                    raise RuntimeError('Private pkg-config module resolved outside the prefix: ' + name)
            flags = run('pkg-config', '--cflags', '--libs', *MODULES, env=env)
            print(json.dumps({'status': 'compile-only', 'prefix': str(prefix),
                              'pkgConfigPath': env['PKG_CONFIG_PATH'], 'linkLibraryPath': env['LD_LIBRARY_PATH'],
                              'pkgConfigFlags': flags, 'manifestSha256': digest(MANIFEST), 'runtimeGate': 'not verified'}, indent=2))
        except BaseException:
            shutil.rmtree(prefix)
            raise


def verify_installed(require_display=True):
    manifest = pins(); host_identity()
    required = {p['name']: p['version'] for p in manifest['packages']}
    required.update(manifest['installedPrerequisites'])
    for name, version in required.items():
        actual = run('dpkg-query', '-W', '-f=${Status} ${Version}', name)
        if actual != 'install ok installed ' + version:
            raise RuntimeError('Missing or changed installed package: ' + name)
    env = dict(os.environ)
    for key in ('PKG_CONFIG_PATH', 'PKG_CONFIG_LIBDIR', 'PKG_CONFIG_SYSROOT_DIR', 'LD_LIBRARY_PATH'):
        env.pop(key, None)
    versions = {name: run('pkg-config', '--modversion', name, env=env) for name in MODULES}
    pcdirs = {name: run('pkg-config', '--variable=pcfiledir', name, env=env) for name in MODULES}
    if not all(pathlib.Path(path).resolve().is_relative_to('/usr') for path in pcdirs.values()):
        raise RuntimeError('pkg-config resolved a non-system prerequisite')
    linker_cache = run('/sbin/ldconfig', '-p', env=env)
    for soname in ('libgtk-3.so.0', 'libwebkit2gtk-4.1.so.0', 'libjavascriptcoregtk-4.1.so.0'):
        if not any(line.strip().startswith(soname + ' ') for line in linker_cache.splitlines()):
            raise RuntimeError('System loader lacks ' + soname)
    paths = run('dpkg-query', '-L', 'libwebkit2gtk-4.1-0').splitlines()
    helpers = [p for p in paths if pathlib.Path(p).name in ('WebKitWebProcess', 'WebKitNetworkProcess')]
    if len(helpers) != 2 or not all(pathlib.Path(p).is_file() and os.access(p, os.X_OK) for p in helpers):
        raise RuntimeError('Installed WebKit process helpers are missing')
    if require_display and not os.environ.get('DISPLAY'):
        raise RuntimeError('An actual X11 DISPLAY is required for the GTK host gate')
    print(json.dumps({'status': 'prerequisites-verified', 'versions': versions, 'pkgConfigDirectories': pcdirs, 'helpers': helpers,
                      'display': os.environ.get('DISPLAY'), 'manifestSha256': digest(MANIFEST), 'runtimeGate': 'not yet run'}, indent=2))


def check_report(path, exit_code, started):
    if exit_code != 0: raise RuntimeError('CTest process failed')
    if started <= 0 or not path.is_file() or path.stat().st_size > 4 * 1024 * 1024 or path.stat().st_mtime < started:
        raise RuntimeError('CTest report is missing or predates the gate')
    root = ET.parse(path).getroot()
    cases = [case for case in root.iter('testcase') if case.attrib.get('name') in TESTS]
    if len(cases) != len(TESTS) or {case.attrib.get('name') for case in cases} != TESTS:
        raise RuntimeError('GTK/WebKit CTest report omitted or duplicated a required case')
    if any(case.attrib.get('status') in ('notrun', 'disabled') or
           any(case.find(tag) is not None for tag in ('failure', 'error', 'skipped')) for case in cases):
        raise RuntimeError('GTK/WebKit test failed or skipped')
    print(json.dumps({'status': 'passed', 'tests': sorted(TESTS)}))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='operation', required=True)
    private = commands.add_parser('prepare-private'); private.add_argument('--prefix', type=pathlib.Path, required=True)
    private.add_argument('--archives', type=pathlib.Path)
    commands.add_parser('verify-installed')
    report = commands.add_parser('check-report'); report.add_argument('--junit', type=pathlib.Path, required=True)
    report.add_argument('--ctest-exit', type=int, required=True)
    report.add_argument('--started', type=float, required=True, help='Gate start UNIX time, captured before CTest')
    args = parser.parse_args()
    if args.operation == 'prepare-private': prepare_private(args.prefix, args.archives)
    elif args.operation == 'verify-installed': verify_installed()
    else: check_report(args.junit, args.ctest_exit, args.started)


if __name__ == '__main__': main()
