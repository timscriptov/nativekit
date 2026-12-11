"""Pure integrity checks for committed registry notice evidence; no network/builds."""
import hashlib
import json
from pathlib import Path
import tomllib
import unittest

HERE = Path(__file__).resolve().parent
LOCK = HERE.parent / 'Cargo.lock'


class InventoryTest(unittest.TestCase):
    def test_pins_match_lock_and_payloads(self):
        packages = tomllib.loads(LOCK.read_text())['package']
        entries = list((HERE / 'registry').glob('*/provenance.json'))
        self.assertTrue(entries)
        for path in entries:
            with self.subTest(path=path):
                proof = json.loads(path.read_text())
                self.assertEqual(path.parent.name, proof['crate'] + '-' + proof['version'])
                matches = [p for p in packages if p['name'] == proof['crate'] and p['version'] == proof['version'] and p.get('checksum') == proof['registryChecksum']]
                self.assertEqual(len(matches), 1)
                self.assertRegex(proof['vcsCommit'], r'^[0-9a-f]{40}$')
                self.assertTrue(proof['upstreamUrl'].startswith('https://'))
                self.assertTrue(proof['files'])
                for name, digest in proof['files'].items():
                    relative = Path(name)
                    self.assertFalse(relative.is_absolute())
                    self.assertTrue(all(part not in ('.', '..') for part in relative.parts))
                    file = (path.parent / relative).resolve()
                    self.assertTrue(file.is_relative_to(path.parent.resolve()))
                    self.assertEqual(hashlib.sha256(file.read_bytes()).hexdigest(), digest)


if __name__ == '__main__':
    unittest.main()
