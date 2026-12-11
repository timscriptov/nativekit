"""Pure installer preflight tests; no root, cgroup, download or package changes."""
import importlib.util
import pathlib
import stat
import unittest
from types import SimpleNamespace
from unittest.mock import patch

source = pathlib.Path(__file__).with_name('install-gtk-webkit.py')
spec = importlib.util.spec_from_file_location('install_gtk_webkit', source)
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class InstallerPreflightTest(unittest.TestCase):
    def setUp(self):
        self.manifest = {'packages': [{'name': f'pkg{i}', 'version': f'1.{i}', 'size': 100, 'installedKiB': 2} for i in range(59)]}
        self.plan = '0 upgraded, 59 newly installed, 0 to remove and 0 not upgraded.\n' + ''.join(
            f'Inst pkg{i} (1.{i} Ubuntu:26.04/resolute [amd64])\n' for i in range(59))

    def test_exact_pins_no_upgrades_or_extra_packages(self):
        module.parse_plan(self.plan, self.manifest)
        for changed in (self.plan.replace('0 upgraded', '1 upgraded'),
                        self.plan.replace('59 newly installed', '58 newly installed'),
                        self.plan.replace('Inst pkg4 (1.4 ', 'Inst pkg4 (9.4 '),
                        self.plan + 'Inst unknown (1.0 Ubuntu [amd64])\n'):
            with self.assertRaises(RuntimeError): module.parse_plan(changed, self.manifest)

    def test_aggregate_limits_allow_kernel_page_rounding_but_not_unbounded(self):
        module.validate_limits('200000 100000', '4160024576')
        for cpu, memory in [('max 100000', '4160024576'), ('200001 100000', '4160024576'),
                            ('200000 100000', 'max'), ('200000 100000', '4160026625')]:
            with self.assertRaises(RuntimeError): module.validate_limits(cpu, memory)

    def test_cache_names_come_from_apt_and_preserve_epoch_encoding(self):
        manifest = {'packages': [
            {'name': 'demo', 'version': '2:1.0', 'filename': 'pool/d/demo_1.0_amd64.deb', 'architecture': 'amd64', 'size': 100},
            {'name': 'other', 'version': '1.0', 'filename': 'pool/o/other_1.0_all.deb', 'architecture': 'all', 'size': 101},
        ]}
        output = "'http://mirror/ubuntu/pool/d/demo_1.0_amd64.deb' demo_2%3a1.0_amd64.deb 100 SHA256:abc\n" + \
                 "'http://mirror/ubuntu/pool/o/other_1.0_all.deb' other_1.0_all.deb 101 SHA256:def\n"
        names = module.parse_cache_names(output, manifest)
        self.assertEqual(names['demo'], 'demo_2%3a1.0_amd64.deb')
        for invalid in (output.replace('demo_2%3a1.0_amd64.deb', '../demo.deb'),
                        output.replace(' 100 SHA256', ' 99 SHA256'), output + output.splitlines()[0] + '\n',
                        output.replace('pool/d/demo_1.0', 'pool/d/unpinned_1.0')):
            with self.assertRaises(RuntimeError): module.parse_cache_names(invalid, manifest)

    def test_cache_simulation_is_offline_and_uses_exact_versions(self):
        cache = pathlib.Path('/tmp/private/archives')
        requested = module.pinned_requests(self.manifest)
        with patch.object(module.prereq, 'run', return_value=self.plan) as command:
            module.simulate(self.manifest, requested, cache)
            args = command.call_args.args
            self.assertIn('--no-download', args)
            self.assertIn('Dir::Cache::archives=/tmp/private/archives/', args)
            self.assertIn('pkg4=1.4', args)
        install = module.apt_install_args(cache, self.manifest)
        for required in ('--no-download', '--no-upgrade', '--no-remove', 'Dir::Cache::archives=/tmp/private/archives/', 'pkg4=1.4'):
            self.assertIn(required, install)
        self.assertNotIn('/tmp/private/archives/pkg4_1.4.deb', install)

    def test_download_uses_ipv4_https_and_validates_the_archive(self):
        package = {'filename': 'pool/example/package.deb', 'size': 123}
        with patch.object(module.subprocess, 'run') as command, \
             patch.object(module.prereq, 'verify_archive') as verify, \
             patch.object(pathlib.Path, 'chmod') as chmod:
            archive = module.download(package, 'https://archive.ubuntu.com/ubuntu/', pathlib.Path('/tmp/private'))
            args = command.call_args.args[0]
            self.assertIn('-4', args)
            self.assertEqual(args[args.index('--proto') + 1], '=https')
            self.assertEqual(args[args.index('--proto-redir') + 1], '=https')
            self.assertEqual(args[args.index('--max-filesize') + 1], '123')
            verify.assert_called_once_with(archive, package)
            chmod.assert_called_once_with(0o644)

    def test_failed_placement_aborts_before_any_apt_operation(self):
        fake_lock = SimpleNamespace(st_mode=stat.S_IFREG | 0o644, st_uid=1000)
        with patch.object(module.os, 'geteuid', return_value=0), \
             patch.object(module.os, 'open', return_value=123), \
             patch.object(module.os, 'fstat', return_value=fake_lock), \
             patch.object(module.os, 'close'), \
             patch.object(module.fcntl, 'flock'), \
             patch.object(module.prereq, 'host_identity'), \
             patch.object(module, 'no_active_service'), \
             patch.object(module, 'join_leaf', side_effect=RuntimeError('cgroup unavailable')), \
             patch.object(module, 'simulate') as simulate:
            with self.assertRaisesRegex(RuntimeError, 'cgroup unavailable'):
                module.install(self.manifest, False)
            simulate.assert_not_called()

    def test_disk_forecast_and_cache_cleanup_filter(self):
        self.assertEqual(module.required_space(self.manifest), 59 * (100 + 2 * 1024) + 2 * 1024**3)
        self.assertTrue(module.eligible_cache_entry('package.deb', stat.S_IFREG | 0o644, 0))
        self.assertFalse(module.eligible_cache_entry('package.deb', stat.S_IFLNK | 0o777, 0))
        self.assertFalse(module.eligible_cache_entry('package.deb', stat.S_IFREG | 0o644, 1000))
        self.assertFalse(module.eligible_cache_entry('lock', stat.S_IFREG | 0o644, 0))


if __name__ == '__main__': unittest.main()
