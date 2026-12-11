#!/usr/bin/env python3
"""Run real Wayland GTK/WebKit C ABI tests on an owned X11-hosted Weston."""
import argparse
import fcntl
import contextlib
import io
import hashlib
import importlib.util
import json
import os
import pathlib
import re
import signal
import socket
import stat
import subprocess
import tempfile
import threading
import time

HERE = pathlib.Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location('gtk_webkit_prerequisites', HERE / 'gtk-webkit-prerequisites.py')
prereq = importlib.util.module_from_spec(spec); spec.loader.exec_module(prereq)
SOURCES = {'webview/native/CMakeLists.txt', 'webview/native/linux/WebViewGtk.cpp',
           'webview/native/linux/NativeKitGtkHost.cpp', 'webview/native/linux/nativekit_gtk_host.h',
           'webview/native/tests/WebViewGtkIntegration.cpp', 'webview/native/tests/GtkHostIntegration.cpp',
           'webview/src/nativeInterop/include/nativekit_webview.h'}
MAX_LOG = 2 * 1024 * 1024


def sha(path):
    h = hashlib.sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(65536), b''): h.update(block)
    return h.hexdigest()


def verify_context():
    if os.geteuid() != 1000: raise RuntimeError('Run the Wayland gate as SDK user 1000, not root')
    group = pathlib.Path('/proc/self/cgroup').read_text()
    if '/nativekit-development.slice/' not in group or not re.search(r'/nativekit-build-[^/\n]+\.service(?:\n|$)', group):
        raise RuntimeError('Run under the canonical nativekit-kmp build.py aggregate service')
    if os.sched_getaffinity(0) != {0, 1}: raise RuntimeError('NativeKit CPU affinity is not 0,1')
    parent = pathlib.Path('/sys/fs/cgroup/user.slice/user-1000.slice/user@1000.service/nativekit.slice/nativekit-development.slice')
    cpu = (parent / 'cpu.max').read_text().split(); memory = (parent / 'memory.max').read_text().strip()
    if len(cpu) != 2 or not all(v.isdigit() for v in cpu) or int(cpu[1]) <= 0 or not 0 < int(cpu[0]) <= 2 * int(cpu[1]):
        raise RuntimeError('NativeKit aggregate CPU limit is unavailable')
    if not memory.isdigit() or not 0 < int(memory) <= 4160026624: raise RuntimeError('NativeKit aggregate RAM limit is unavailable')
    lock = pathlib.Path('/run/user/1000/nativekit-build-1000.lock')
    fd = os.open(lock, os.O_RDWR | os.O_NOFOLLOW)
    try:
        info = os.fstat(fd)
        if not stat.S_ISREG(info.st_mode) or info.st_uid != 1000: raise RuntimeError('Invalid NativeKit build lock')
        try: fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError: return
        fcntl.flock(fd, fcntl.LOCK_UN)
        raise RuntimeError('NativeKit aggregate build lock is not held')
    finally: os.close(fd)


def validate_sources(root, manifest):
    values = json.loads(manifest.read_text())
    if not isinstance(values, dict) or set(values) != SOURCES: raise RuntimeError('Source hash inventory is incomplete')
    for relative, expected in values.items():
        path = (root / relative).resolve()
        if not path.is_relative_to(root) or not path.is_file() or not isinstance(expected, str) or not re.fullmatch('[0-9a-f]{64}', expected) or sha(path) != expected:
            raise RuntimeError('Fresh WebView source hash mismatch: ' + relative)
    return values


def validate_binary(path, expected, since):
    if not path.is_absolute() or not path.is_file() or not re.fullmatch('[0-9a-f]{64}', expected) or path.stat().st_mtime < since or sha(path) != expected:
        raise RuntimeError('Fresh CMake binary path, timestamp or hash mismatch: ' + path.name)


class Capture:
    def __init__(self, process, path):
        self.process, self.path, self.overflow, self.error = process, path, False, None
        self.output = path.open('xb')
        self.thread = threading.Thread(target=self.drain, daemon=True); self.thread.start()
    def drain(self):
        used = 0
        try:
            with self.output as output:
                for data in iter(lambda: self.process.stdout.read(65536), b''):
                    left = MAX_LOG - used
                    if len(data) > left: self.overflow = True
                    if left > 0: output.write(data[:left]); used += min(len(data), left)
        except BaseException as error:
            self.error = error
    def finish(self):
        self.thread.join(10)
        if self.thread.is_alive(): raise RuntimeError('Process log reader did not join')
        if self.error is not None: raise RuntimeError('Process log capture failed') from self.error
        if self.overflow: raise RuntimeError('Process log exceeded its bounded capture')


def stop_group(process):
    if process is None: return
    try: os.killpg(process.pid, signal.SIGTERM)
    except ProcessLookupError: pass
    try: process.wait(timeout=5)
    except subprocess.TimeoutExpired:
        try: os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError: pass
        process.wait(timeout=5)
    # Descendants may outlive their leader. Remove only this owned process group.
    try: os.killpg(process.pid, signal.SIGKILL)
    except ProcessLookupError: pass


def validate_parent_display(value):
    # Only an explicitly selected local Unix X11 display can host Weston.
    match = re.fullmatch(r':([0-9]{1,5})(?:\.[0-9]{1,3})?', value)
    if match is None: raise RuntimeError('Weston parent DISPLAY must be a local :N or :N.screen')
    socket_path = pathlib.Path('/tmp/.X11-unix') / ('X' + str(int(match.group(1))))
    if not socket_path.is_socket(): raise RuntimeError('Weston parent X11 Unix socket is unavailable')
    return value


def create_runtime():
    # The canonical runner may inherit a very long TMPDIR; Wayland Unix
    # socket paths must fit sockaddr_un. This directory holds only small
    # compositor runtime state, not browser caches or build outputs.
    return tempfile.TemporaryDirectory(prefix='nativekit-wayland-', dir='/tmp')


def wayland_environment(runtime, build, inherited):
    env = dict(inherited, XDG_RUNTIME_DIR=runtime, WAYLAND_DISPLAY='nativekit-gate',
               GDK_BACKEND='wayland', XDG_SESSION_TYPE='wayland')
    for key in ('DISPLAY', 'WAYLAND_SOCKET', 'LD_PRELOAD', 'LD_AUDIT',
                'WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS', 'WEBKIT_EXEC_PATH'):
        env.pop(key, None)
    env['LD_LIBRARY_PATH'] = str(build)
    return env


def wait_socket(process, path):
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        if process.poll() is not None: raise RuntimeError('Weston exited before readiness')
        if path.exists() and stat.S_ISSOCK(path.stat().st_mode):
            try:
                with socket.socket(socket.AF_UNIX) as client: client.connect(str(path))
                return
            except OSError: pass
        time.sleep(.05)
    raise RuntimeError('Weston Wayland socket readiness timed out')


def wait_tests(process, weston):
    deadline = time.monotonic() + 300
    while process.poll() is None:
        if weston.poll() is not None: raise RuntimeError('Weston exited during C ABI tests')
        if time.monotonic() >= deadline: raise RuntimeError('Wayland C ABI test deadline exceeded')
        time.sleep(.1)
    return process.returncode


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for option in ('source-root', 'source-manifest', 'build-dir', 'weston', 'report'):
        parser.add_argument('--' + option, type=pathlib.Path, required=True)
    for option in ('helper-sha256', 'webview-test-sha256', 'gtk-test-sha256', 'weston-sha256'):
        parser.add_argument('--' + option, required=True)
    parser.add_argument('--built-not-before', type=float, required=True)
    parser.add_argument('--parent-display', required=True, help='Local Unix X11 display for Weston only')
    args = parser.parse_args()
    if not args.report.is_absolute(): raise RuntimeError('Gate report path must be absolute')
    report = args.report
    paths = {name: pathlib.Path(str(report) + suffix) for name, suffix in [('weston', '.weston.log'), ('ctest', '.ctest.log'), ('junit', '.junit.xml')]}
    if report.exists() or report.is_symlink() or any(p.exists() or p.is_symlink() for p in paths.values()):
        raise RuntimeError('Gate report paths must be fresh')
    report.parent.mkdir(parents=True, exist_ok=True)
    record = {'status': 'failed', 'backend': 'X11-hosted Weston/pixman', 'scope': 'real Wayland clients; not physical DRM/GPU', 'tests': [], 'started': time.time()}
    weston = ctest = weston_log = ctest_log = runtime_dir = None
    interrupted = {}
    def interrupt(number, _frame): raise InterruptedError('Signal ' + str(number))
    for number in (signal.SIGINT, signal.SIGTERM, signal.SIGHUP): interrupted[number] = signal.signal(number, interrupt)
    try:
        verify_context()
        if not args.source_root.is_absolute() or not args.build_dir.is_absolute() or not args.source_manifest.is_absolute():
            raise RuntimeError('All gate paths must be absolute')
        root = args.source_root.resolve(strict=True); build = args.build_dir.resolve(strict=True)
        if args.built_not_before <= 0 or args.built_not_before > time.time(): raise RuntimeError('Invalid fresh build timestamp')
        record['sources'] = validate_sources(root, args.source_manifest)
        cache = set((build / 'CMakeCache.txt').read_text().splitlines())
        if 'NATIVEKIT_WEBVIEW_TESTS:BOOL=ON' not in cache or 'CMAKE_HOME_DIRECTORY:INTERNAL=' + str(root / 'webview/native') not in cache:
            raise RuntimeError('CMake build does not match SDK source and enabled tests')
        binaries = {'helper': (build / 'libnativekit_webview.so', args.helper_sha256),
                    'webview': (build / 'webview_gtk_integration', args.webview_test_sha256),
                    'gtk': (build / 'gtk_host_integration', args.gtk_test_sha256)}
        for path, digest in binaries.values(): validate_binary(path, digest, args.built_not_before)
        validate_binary(args.weston, args.weston_sha256, 1)
        if args.weston.resolve() != pathlib.Path('/usr/bin/weston').resolve(): raise RuntimeError('Use the installed distribution Weston')
        installed = subprocess.run(['dpkg-query', '-W', '-f=${Version}', 'weston'], capture_output=True, text=True, timeout=10, check=True).stdout.strip()
        if installed != '14.0.2-5': raise RuntimeError('The reviewed Weston 14.0.2-5 package is required')
        if not os.access(args.weston, os.X_OK): raise RuntimeError('Weston is not executable')
        record['binaries'] = {key: {'path': str(path), 'sha256': digest} for key, (path, digest) in binaries.items()}
        record['westonSha256'] = args.weston_sha256
        runtime_dir = create_runtime()
        runtime = runtime_dir.name
        os.chmod(runtime, 0o700)
        env = wayland_environment(runtime, build, os.environ)
        parent_env = dict(env, DISPLAY=validate_parent_display(args.parent_display))
        for name in ('webview', 'gtk'):
            probe = subprocess.run(['ldd', str(binaries[name][0])], env=env, text=True, capture_output=True, timeout=15, check=True)
            match = re.search(r'^\s*libnativekit_webview\.so\s*=>\s*(.*?)\s+\(0x[0-9a-fA-F]+\)', probe.stdout, re.M)
            if 'not found' in probe.stdout or not match or pathlib.Path(match.group(1)).resolve() != binaries['helper'][0].resolve():
                raise RuntimeError('C ABI test is not linked to the pinned fresh helper')
        weston = subprocess.Popen([str(args.weston), '--backend=x11', '--renderer=pixman',
            '--socket=nativekit-gate', '--idle-time=0', '--no-config'], env=parent_env, stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, start_new_session=True)
        weston_log = Capture(weston, paths['weston']); wait_socket(weston, pathlib.Path(runtime) / 'nativekit-gate')
        ctest = subprocess.Popen(['ctest', '--test-dir', str(build), '--output-on-failure', '--output-junit', str(paths['junit']),
            '-R', '^(webview_gtk_integration|gtk_host_integration)$'], env=env, stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, start_new_session=True)
        ctest_log = Capture(ctest, paths['ctest']); code = wait_tests(ctest, weston)
        with contextlib.redirect_stdout(io.StringIO()):
            prereq.check_report(paths['junit'], code, record['started'])
        if weston.poll() is not None: raise RuntimeError('Weston exited before test completion')
        for path, digest in binaries.values(): validate_binary(path, digest, args.built_not_before)
        validate_sources(root, args.source_manifest)
        record.update(status='passed', tests=sorted(prereq.TESTS))
    except BaseException as error:
        record.update(status='failed', error=type(error).__name__ + ': ' + str(error)[:512])
    finally:
        for number in interrupted: signal.signal(number, signal.SIG_IGN)
        for process in (ctest, weston):
            try: stop_group(process)
            except BaseException as error: record.update(status='failed', cleanupError=type(error).__name__)
        for capture in (ctest_log, weston_log):
            if capture:
                try: capture.finish()
                except BaseException as error: record.update(status='failed', logError=type(error).__name__)
        if runtime_dir is not None:
            try: runtime_dir.cleanup()
            except BaseException as error: record.update(status='failed', cleanupError=type(error).__name__)
        for number, handler in interrupted.items(): signal.signal(number, handler)
        record['finished'] = time.time()
        with report.open('x') as stream: json.dump(record, stream, indent=2); stream.write('\n')
    print(json.dumps({'status': record['status'], 'report': str(report)}))
    return 0 if record['status'] == 'passed' else 1


if __name__ == '__main__': raise SystemExit(main())
