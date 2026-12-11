"""Pure security/report fixtures, no package manager changes or GUI."""
import hashlib
import importlib.util
import pathlib
import tempfile
import unittest
from contextlib import redirect_stdout
from io import StringIO

source = pathlib.Path(__file__).with_name('gtk-webkit-prerequisites.py')
spec = importlib.util.spec_from_file_location('gtk_webkit_prerequisites', source)
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class PrerequisiteFixtureTest(unittest.TestCase):
    def test_digest_changes_when_archive_changes(self):
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory) / 'fixture.deb'
            path.write_bytes(b'fixture')
            self.assertEqual(module.digest(path), hashlib.sha256(b'fixture').hexdigest())
            path.write_bytes(b'altered')
            self.assertNotEqual(module.digest(path), hashlib.sha256(b'fixture').hexdigest())

    def test_report_requires_both_tests_without_skips_or_process_failure(self):
        with tempfile.TemporaryDirectory() as directory:
            report = pathlib.Path(directory) / 'junit.xml'
            def write(extra=''):
                report.write_text('<testsuite><testcase name="webview_gtk_integration"/>'
                                  '<testcase name="gtk_host_integration">' + extra + '</testcase></testsuite>')
            write()
            with redirect_stdout(StringIO()): module.check_report(report, 0, 1)
            with self.assertRaises(RuntimeError): module.check_report(report, 1, 1)
            with self.assertRaises(RuntimeError): module.check_report(report, 0, report.stat().st_mtime + 100)
            for outcome in ('<skipped/>', '<failure/>', '<error/>'):
                write(outcome)
                with self.assertRaises(RuntimeError): module.check_report(report, 0, 1)
            report.write_text('<testsuite><testcase name="webview_gtk_integration"/></testsuite>')
            with self.assertRaises(RuntimeError): module.check_report(report, 0, 1)


if __name__ == '__main__': unittest.main()
