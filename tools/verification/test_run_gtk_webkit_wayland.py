"""Pure Wayland runner checks; no compositor, CMake, or native execution."""
import hashlib
import importlib.util
import json
import pathlib
import socket
import tempfile
import unittest
from types import SimpleNamespace
from unittest.mock import patch

source = pathlib.Path(__file__).with_name('run-gtk-webkit-wayland.py')
spec = importlib.util.spec_from_file_location('run_gtk_webkit_wayland', source)
module = importlib.util.module_from_spec(spec); spec.loader.exec_module(module)


class WaylandRunnerTest(unittest.TestCase):
    def test_source_inventory_and_fresh_binary_hash(self):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory).resolve(); inventory = {}
            for relative in module.SOURCES:
                file = root / relative; file.parent.mkdir(parents=True, exist_ok=True); file.write_bytes(relative.encode())
                inventory[relative] = hashlib.sha256(relative.encode()).hexdigest()
            manifest = root / 'manifest.json'; manifest.write_text(json.dumps(inventory))
            self.assertEqual(module.validate_sources(root, manifest), inventory)
            artifact = root / 'fresh.bin'; artifact.write_bytes(b'fresh')
            expected = hashlib.sha256(b'fresh').hexdigest()
            module.validate_binary(artifact, expected, 1)
            with self.assertRaises(RuntimeError): module.validate_binary(artifact, expected, artifact.stat().st_mtime + 10)
            artifact.write_bytes(b'changed')
            with self.assertRaises(RuntimeError): module.validate_binary(artifact, expected, 1)
            (root / next(iter(module.SOURCES))).write_text('changed')
            with self.assertRaises(RuntimeError): module.validate_sources(root, manifest)

    def test_short_runtime_directory_and_no_webkit_or_x11_override(self):
        with patch.object(module.tempfile, 'TemporaryDirectory', return_value=object()) as directory:
            module.create_runtime()
            self.assertEqual(directory.call_args.kwargs['dir'], '/tmp')
        env = module.wayland_environment('/tmp/private', pathlib.Path('/build'), {
            'TMPDIR': '/long/host/cache', 'DISPLAY': ':10', 'WEBKIT_EXEC_PATH': '/old/helpers',
            'WAYLAND_SOCKET': '4', 'WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS': '1'})
        self.assertEqual(env['XDG_RUNTIME_DIR'], '/tmp/private')
        self.assertEqual(env['GDK_BACKEND'], 'wayland')
        for key in ('DISPLAY', 'WEBKIT_EXEC_PATH', 'WAYLAND_SOCKET', 'WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS'):
            self.assertNotIn(key, env)
        self.assertEqual(env['TMPDIR'], '/long/host/cache')

    def test_audio_routes_preserve_explicit_values_without_replacement(self):
        with tempfile.TemporaryDirectory() as directory:
            runtime = pathlib.Path(directory) / 'runtime'
            pulse = runtime / 'pulse' / 'native'
            pipewire = runtime / 'pipewire-0'
            pulse.parent.mkdir(parents=True)
            runtime.mkdir(exist_ok=True)
            with socket.socket(socket.AF_UNIX) as server:
                server.bind(str(pulse))
            with socket.socket(socket.AF_UNIX) as server:
                server.bind(str(pipewire))
            inherited = {
                'XDG_RUNTIME_DIR': str(runtime),
                'PULSE_SERVER': 'unix:/configured/pulse',
                'PIPEWIRE_RUNTIME_DIR': '/configured/pipewire',
            }
            env = module.wayland_environment('/tmp/private-wayland', pathlib.Path('/build'), inherited)
            self.assertEqual(env['PULSE_SERVER'], inherited['PULSE_SERVER'])
            self.assertEqual(env['PIPEWIRE_RUNTIME_DIR'], inherited['PIPEWIRE_RUNTIME_DIR'])
            self.assertEqual(inherited['XDG_RUNTIME_DIR'], str(runtime))

    def test_audio_routes_are_derived_only_from_existing_unix_sockets(self):
        with tempfile.TemporaryDirectory() as directory:
            runtime = pathlib.Path(directory).resolve() / 'runtime'
            pulse = runtime / 'pulse' / 'native'
            pipewire = runtime / 'pipewire-0'
            pulse.parent.mkdir(parents=True)
            runtime.mkdir(exist_ok=True)
            with socket.socket(socket.AF_UNIX) as server:
                server.bind(str(pulse))
            pulse_only = module.wayland_environment('/tmp/private-wayland', pathlib.Path('/build'), {
                'XDG_RUNTIME_DIR': str(runtime),
            })
            self.assertEqual(pulse_only['PULSE_SERVER'], 'unix:' + str(pulse))
            self.assertNotIn('PIPEWIRE_RUNTIME_DIR', pulse_only)

            with socket.socket(socket.AF_UNIX) as server:
                server.bind(str(pipewire))
            env = module.wayland_environment('/tmp/private-wayland', pathlib.Path('/build'), {
                'XDG_RUNTIME_DIR': str(runtime),
            })
            self.assertEqual(env['PULSE_SERVER'], 'unix:' + str(pulse))
            self.assertEqual(env['PIPEWIRE_RUNTIME_DIR'], str(runtime))

            empty_runtime = pathlib.Path(directory).resolve() / 'empty-runtime'
            empty_runtime.mkdir()
            no_routes = module.wayland_environment('/tmp/private-wayland', pathlib.Path('/build'), {
                'XDG_RUNTIME_DIR': str(empty_runtime),
            })
            self.assertNotIn('PULSE_SERVER', no_routes)
            self.assertNotIn('PIPEWIRE_RUNTIME_DIR', no_routes)

    def test_parent_display_only_accepts_existing_local_unix_socket(self):
        with patch.object(pathlib.Path, 'is_socket', autospec=True, return_value=True) as probe:
            self.assertEqual(module.validate_parent_display(':10.0'), ':10.0')
            self.assertEqual(str(probe.call_args.args[0]), '/tmp/.X11-unix/X10')
        for value in ('host:10', '127.0.0.1:10', 'tcp/:10', ':10/other', ':10.0extra', ''):
            with self.assertRaises(RuntimeError): module.validate_parent_display(value)
        with patch.object(pathlib.Path, 'is_socket', return_value=False):
            with self.assertRaises(RuntimeError): module.validate_parent_display(':10')

    def test_kotlin_reports_require_both_fresh_cases_without_skips(self):
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory).resolve() / 'platform/test-results/linuxX64Test'
            path.mkdir(parents=True)
            report = path / 'TEST-gtk.xml'
            input_case = '<testcase classname="com.mcal.GtkTextInputTest" name="surroundingDeletionOffsetsDoNotSplitSurrogatePairs"/>'
            window_case = '<testcase classname="com.mcal.GtkWindowHostTest" name="publicGtkWindowRendersObservesFramesLoadsWebViewAndJoinsFinalizers"/>'
            report.write_text('<testsuite>' + input_case + window_case + '</testsuite>')
            self.assertEqual(set(module.verify_kotlin_xml(path, 1)), module.KOTLIN_TESTS)
            with self.assertRaises(RuntimeError): module.verify_kotlin_xml(path, report.stat().st_mtime + 10)
            report.write_text('<testsuite>' + input_case + window_case + window_case + '</testsuite>')
            with self.assertRaises(RuntimeError): module.verify_kotlin_xml(path, 1)
            report.write_text('<testsuite>' + input_case + window_case.replace('/>', '><skipped/></testcase>') + '</testsuite>')
            with self.assertRaises(RuntimeError): module.verify_kotlin_xml(path, 1)
            report.write_text('<!DOCTYPE testsuite><testsuite/>')
            with self.assertRaises(RuntimeError): module.verify_kotlin_xml(path, 1)
            marker = path / 'keep.txt'; marker.write_text('keep')
            module.clear_kotlin_xml(path)
            self.assertFalse(report.exists()); self.assertTrue(marker.exists())

    def test_kotlin_reports_accept_canonical_relocated_build_directory(self):
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory).resolve() / 'platform-build-current/test-results/linuxX64Test'
            path.mkdir(parents=True)
            stale = path / 'TEST-stale.xml'; stale.write_text('old')
            module.clear_kotlin_xml(path)
            self.assertFalse(stale.exists())
            self.assertEqual(module.kotlin_xml_directory(path), path)

    def test_kotlin_report_cleanup_rejects_unrelated_or_symlink_files(self):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory).resolve()
            with self.assertRaises(RuntimeError): module.clear_kotlin_xml(root / 'unrelated')
            path = root / 'platform/test-results/linuxX64Test'; path.mkdir(parents=True)
            target = root / 'original'; target.write_text('keep')
            (path / 'TEST-link.xml').symlink_to(target)
            with self.assertRaises(RuntimeError): module.clear_kotlin_xml(path)
            self.assertEqual(target.read_text(), 'keep')

    def test_compositor_death_aborts_test_wait(self):
        process = SimpleNamespace(poll=lambda: None)
        compositor = SimpleNamespace(poll=lambda: 1)
        with self.assertRaisesRegex(RuntimeError, 'Weston exited'):
            module.wait_tests(process, compositor)

    def test_owned_group_cleanup_targets_its_process_group(self):
        process = SimpleNamespace(pid=4321, wait=lambda timeout: 0)
        with patch.object(module.os, 'killpg') as kill:
            module.stop_group(process)
        self.assertEqual(kill.call_count, 2)
        self.assertTrue(all(call.args[0] == 4321 for call in kill.call_args_list))


if __name__ == '__main__': unittest.main()
