#!/usr/bin/env python3
"""Reviewable one-time host prerequisite installation. --plan is read-only."""
import argparse
import fcntl
import importlib.util
import json
import os
import pathlib
import pwd
import re
import shlex
import shutil
import signal
import stat
import subprocess
import tempfile
import time
import urllib.parse

SCRIPT = pathlib.Path(__file__).with_name('gtk-webkit-prerequisites.py')
spec = importlib.util.spec_from_file_location('gtk_webkit_prerequisites', SCRIPT)
prereq = importlib.util.module_from_spec(spec)
spec.loader.exec_module(prereq)
USER = 1000
LOCK = pathlib.Path('/run/user/1000/nativekit-build-1000.lock')
CGROOT = pathlib.Path('/sys/fs/cgroup')
PARENT = CGROOT / 'user.slice/user-1000.slice/user@1000.service/nativekit.slice/nativekit-development.slice'
GUARD = 2 * 1024**3


def required_space(manifest):
    return sum(p['size'] + p['installedKiB'] * 1024 for p in manifest['packages']) + GUARD


def parse_plan(output, manifest):
    if not re.search(r'^0 upgraded, 59 newly installed, 0 to remove', output, re.M):
        raise RuntimeError('APT plan must contain exactly 59 new packages, zero upgrades and zero removals')
    plan = [(m.group(1), m.group(2)) for line in output.splitlines()
            if (m := re.match(r'^Inst (\S+) \((\S+)', line))]
    expected = {(p['name'], p['version']) for p in manifest['packages']}
    if len(plan) != len(expected) or set(plan) != expected: raise RuntimeError('APT plan differs from pinned versions')


def validate_limits(cpu, memory):
    fields = cpu.split()
    if len(fields) != 2 or not all(v.isdigit() for v in fields): raise RuntimeError('Cannot verify aggregate CPU limit')
    quota, period = map(int, fields)
    if period <= 0 or quota <= 0 or quota > 2 * period: raise RuntimeError('Aggregate CPU exceeds two cores')
    if not memory.isdigit() or not 0 < int(memory) <= 4160026624: raise RuntimeError('Cannot verify aggregate RAM limit')


def eligible_cache_entry(name, mode, owner):
    return name.endswith('.deb') and stat.S_ISREG(mode) and owner == 0


def cache_files():
    base = pathlib.Path('/var/cache/apt/archives')
    if base.is_symlink() or not base.is_dir(): raise RuntimeError('APT cache directory is unavailable')
    result = []
    for path in base.glob('*.deb'):
        info = path.lstat()
        if eligible_cache_entry(path.name, info.st_mode, info.st_uid): result.append(path)
    return result


def check_existing_prerequisites(manifest):
    for name, version in manifest['installedPrerequisites'].items():
        actual = prereq.run('dpkg-query', '-W', '-f=${Status} ${Version}', name)
        if actual != 'install ok installed ' + version:
            raise RuntimeError('Previously installed prerequisite changed: ' + name)


def cache_option(cache):
    if not cache.is_absolute(): raise RuntimeError('APT cache path must be absolute')
    return 'Dir::Cache::archives=' + str(cache) + '/'


def pinned_requests(manifest):
    return [p['name'] + '=' + p['version'] for p in manifest['packages']]


def apt_install_args(cache, manifest):
    return ['apt-get', '-o', cache_option(cache), '--no-download', '--no-install-recommends',
            '--no-upgrade', '--no-remove', '-y', 'install', *pinned_requests(manifest)]


def parse_cache_names(output, manifest):
    expected = {p['filename']: p for p in manifest['packages']}
    result = {}; used = set()
    for line in output.splitlines():
        if not line.startswith("'"): continue
        fields = shlex.split(line)
        if len(fields) < 3: raise RuntimeError('Malformed APT archive URI record')
        uri, name, size = fields[:3]
        path = urllib.parse.unquote(urllib.parse.urlsplit(uri).path).lstrip('/')
        matches = [filename for filename in expected if path == filename or path.endswith('/' + filename)]
        if len(matches) != 1: raise RuntimeError('APT requested an unpinned package archive')
        package = expected[matches[0]]
        if (not re.fullmatch(r'[A-Za-z0-9._+%~:-]+\.deb', name) or '/' in name or name in used or
            not name.startswith(package['name'] + '_') or not name.endswith('_' + package['architecture'] + '.deb') or
            not size.isdigit() or int(size) != package['size']):
            raise RuntimeError('Invalid APT archive cache filename or size')
        if package['name'] in result: raise RuntimeError('Duplicate APT package archive')
        result[package['name']] = name; used.add(name)
    if set(result) != {p['name'] for p in manifest['packages']}:
        raise RuntimeError('APT archive list does not match the pinned package set')
    return result


def simulate(manifest, files=None, cache=None):
    requested = [str(p) for p in files] if files is not None else manifest['requested']
    options = ['-o', cache_option(cache), '--no-download'] if cache is not None else []
    output = prereq.run('apt-get', '-s', *options, '--no-install-recommends', '--no-upgrade', '--no-remove', 'install', *requested,
                         env=dict(os.environ, LC_ALL='C'))
    parse_plan(output, manifest)
    return output


def no_active_service():
    command = ['runuser', '-u', pwd.getpwuid(USER).pw_name, '--', 'env', 'XDG_RUNTIME_DIR=/run/user/1000',
               'DBUS_SESSION_BUS_ADDRESS=unix:path=/run/user/1000/bus', 'systemctl', '--user',
               'list-units', '--type=service', '--state=active,activating', '--no-legend', '--plain']
    result = subprocess.run(command, capture_output=True, text=True)
    if result.returncode: raise RuntimeError('Cannot verify user service manager')
    if any(line.strip().startswith('nativekit-') for line in result.stdout.splitlines()):
        raise RuntimeError('A NativeKit service is active')


def current_cgroup():
    lines = pathlib.Path('/proc/self/cgroup').read_text().splitlines()
    matches = [line.split(':', 2)[2] for line in lines if line.startswith('0::')]
    if len(matches) != 1 or not matches[0].startswith('/') or '..' in pathlib.PurePosixPath(matches[0]).parts:
        raise RuntimeError('Cannot determine original unified cgroup')
    return CGROOT / matches[0].lstrip('/')


def join_leaf():
    if not PARENT.is_dir() or PARENT.is_symlink(): raise RuntimeError('NativeKit aggregate cgroup is unavailable')
    validate_limits((PARENT / 'cpu.max').read_text().strip(), (PARENT / 'memory.max').read_text().strip())
    original = current_cgroup()
    affinity = os.sched_getaffinity(0)
    if not {0, 1}.issubset(affinity): raise RuntimeError('NativeKit CPUs 0 and 1 are unavailable')
    leaf = PARENT / ('nativekit-prereq-%d-%x' % (os.getpid(), int.from_bytes(os.urandom(8), 'big')))
    try:
        leaf.mkdir()
        os.sched_setaffinity(0, {0, 1})
        (leaf / 'cgroup.procs').write_text(str(os.getpid()))
        if current_cgroup() != leaf or os.sched_getaffinity(0) != {0, 1}:
            raise RuntimeError('Failed to enter aggregate cgroup and CPU set')
        validate_limits((PARENT / 'cpu.max').read_text().strip(), (PARENT / 'memory.max').read_text().strip())
    except BaseException:
        try:
            if current_cgroup() == leaf: (original / 'cgroup.procs').write_text(str(os.getpid()))
        finally:
            os.sched_setaffinity(0, affinity)
            if leaf.exists(): leaf.rmdir()
        raise
    return original, affinity, leaf


def leave_leaf(original, affinity, leaf):
    try:
        (original / 'cgroup.procs').write_text(str(os.getpid()))
        if current_cgroup() != original: raise RuntimeError('Failed to restore original cgroup')
    finally:
        os.sched_setaffinity(0, affinity)
    deadline = time.monotonic() + 10
    while (leaf / 'cgroup.procs').read_text().strip():
        if time.monotonic() >= deadline: raise RuntimeError('Installer cgroup still has child processes')
        time.sleep(.05)
    leaf.rmdir()


def download(package, base, directory, cache_name=None):
    name = cache_name or pathlib.PurePosixPath(package['filename']).name
    archive = directory / name
    # The host previously could not reach Ubuntu mirrors over IPv6. Keep TLS
    # verification and HTTPS-only redirects while explicitly selecting IPv4.
    subprocess.run(['/usr/bin/curl', '-4', '--fail', '--silent', '--show-error',
                    '--location', '--proto', '=https', '--proto-redir', '=https',
                    '--max-time', '180', '--max-filesize', str(package['size']),
                    '--output', str(archive), base + package['filename']], check=True)
    prereq.verify_archive(archive, package)
    # The containing directory is root-owned; make the verified file readable
    # by APT's _apt sandbox even when sudo inherited a restrictive umask.
    archive.chmod(0o644)
    return archive


def install(manifest, clean_cache):
    if os.geteuid() != 0: raise RuntimeError('--install requires root; run the reviewed script with sudo')
    prereq.host_identity()
    descriptor = os.open(LOCK, os.O_RDWR | os.O_NOFOLLOW)
    try:
        info = os.fstat(descriptor)
        if not stat.S_ISREG(info.st_mode) or info.st_uid != USER: raise RuntimeError('Invalid NativeKit build lock')
        try: fcntl.flock(descriptor, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError: raise RuntimeError('A NativeKit build owns the shared lock') from None
        no_active_service()
        previous_handlers = {}
        def interrupt(signum, _frame): raise InterruptedError('Installer interrupted by signal %d' % signum)
        for number in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP):
            previous_handlers[number] = signal.signal(number, interrupt)
        placement = None
        try:
            placement = join_leaf()
            check_existing_prerequisites(manifest)
            available = shutil.disk_usage('/').free
            reclaim = sum(p.stat().st_size for p in cache_files()) if clean_cache else 0
            if available + reclaim < required_space(manifest): raise RuntimeError('Insufficient disk for pinned packages and 2 GiB guard')
            if clean_cache:
                for path in cache_files(): path.unlink()
            if shutil.disk_usage('/').free < required_space(manifest): raise RuntimeError('Disk guard failed after optional cache cleanup')
            simulate(manifest)
            if os.stat('/var/tmp').st_dev != os.stat('/').st_dev: raise RuntimeError('/var/tmp must share the guarded root filesystem')
            with tempfile.TemporaryDirectory(prefix='nativekit-gtk-webkit-', dir='/var/tmp') as directory:
                # Packages contain no secrets. A root-owned, non-writable directory
                # allows APT's _apt sandbox to read the verified local archives.
                os.chmod(directory, 0o755)
                cache = pathlib.Path(directory) / 'archives'; cache.mkdir(mode=0o755); os.chmod(cache, 0o755)
                partial = cache / 'partial'; partial.mkdir(mode=0o700)
                apt_user = pwd.getpwnam('_apt'); os.chown(partial, apt_user.pw_uid, apt_user.pw_gid)
                requested = pinned_requests(manifest)
                uris = prereq.run('apt-get', '--print-uris', '-o', cache_option(cache), '--no-install-recommends',
                                  '--no-upgrade', '--no-remove', 'install', *requested, env=dict(os.environ, LC_ALL='C'))
                names = parse_cache_names(uris, manifest)
                files = [download(package, manifest['baseUrl'], cache, names[package['name']]) for package in manifest['packages']]
                # Preserve the reviewed local-file simulation, then additionally
                # verify the exact version-pinned cache-backed APT plan.
                simulate(manifest, files)
                simulate(manifest, requested, cache)
                remaining = sum(p['installedKiB'] * 1024 for p in manifest['packages']) + GUARD
                if shutil.disk_usage('/').free < remaining: raise RuntimeError('Disk guard failed before APT installation')
                for file, package in zip(files, manifest['packages']): prereq.verify_archive(file, package)
                subprocess.run(apt_install_args(cache, manifest), check=True,
                               env=dict(os.environ, LC_ALL='C', DEBIAN_FRONTEND='noninteractive'))
            prereq.verify_installed(require_display=False)
        finally:
            # A second signal must not interrupt cgroup/affinity restoration.
            for number in previous_handlers: signal.signal(number, signal.SIG_IGN)
            try:
                if placement is not None: leave_leaf(*placement)
            finally:
                for number, handler in previous_handlers.items(): signal.signal(number, handler)
    finally:
        os.close(descriptor)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument('--plan', action='store_true'); group.add_argument('--install', action='store_true')
    parser.add_argument('--clean-apt-cache', action='store_true', help='Explicitly remove only root-owned regular /var/cache/apt/archives/*.deb')
    args = parser.parse_args()
    if args.plan and args.clean_apt_cache: parser.error('--clean-apt-cache is only valid with --install')
    manifest = prereq.pins(); prereq.host_identity()
    if args.plan:
        check_existing_prerequisites(manifest)
        simulate(manifest)
        free = shutil.disk_usage('/').free
        print(json.dumps({'operation': 'plan', 'packages': len(manifest['packages']),
            'packagePins': [{'name': p['name'], 'version': p['version'], 'sha256': p['sha256']} for p in manifest['packages']],
            'downloadBytes': sum(p['size'] for p in manifest['packages']),
            'installedBytes': sum(p['installedKiB'] * 1024 for p in manifest['packages']),
            'requiredFreeBytes': required_space(manifest), 'rootFreeBytes': free,
            'sufficientWithoutCleanup': free >= required_space(manifest), 'runtimeGate': 'not run'}, indent=2))
    else:
        install(manifest, args.clean_apt_cache)


if __name__ == '__main__': main()
