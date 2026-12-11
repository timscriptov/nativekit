"""Pure archive identity checks; no downloads, compilers or external tools."""
import hashlib
import importlib.util
import pathlib
import tempfile
import unittest

path = pathlib.Path(__file__).with_name('bootstrap-mingw.py')
spec = importlib.util.spec_from_file_location('bootstrap_mingw', path)
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class ArchiveVerificationTest(unittest.TestCase):
    def test_pins_are_unique_and_complete(self):
        self.assertEqual(len(module.PACKAGES), 8)
        self.assertEqual(len({module.archive_name(p) for p in module.PACKAGES}), 8)
        for package in module.PACKAGES:
            self.assertGreater(package[-2], 0)
            self.assertRegex(package[-1], r'^[0-9a-f]{64}$')

    def test_hash_and_length_rejection(self):
        content = b'fixture archive'
        package = ('fixture', '1', 'all', 'unused', len(content), hashlib.sha256(content).hexdigest())
        with tempfile.TemporaryDirectory() as directory:
            archive = pathlib.Path(directory) / 'fixture.deb'
            archive.write_bytes(content)
            module.verify(archive, package)
            archive.write_bytes(b'bad archive')
            with self.assertRaises(ValueError):
                module.verify(archive, package)
            archive.write_bytes(content + b'x')
            with self.assertRaises(ValueError):
                module.verify(archive, package)


if __name__ == '__main__':
    unittest.main()
